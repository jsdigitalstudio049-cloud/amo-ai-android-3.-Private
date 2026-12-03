package com.amoai.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.text.InputType;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public class MainActivity extends Activity {

    // Owner ki public key (is se sirf code check hota hai, code ban nahi sakta)
    private static final String OWNER_PUBLIC_KEY =
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE66busVdnx5HwW0reaJHUzrk1hYGKBn9us2aW/tWnexBDtct15096EBvfmYgrTp7JG7tWoB6somAS9Zc0gvK6MQ==";

    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int BG = Color.parseColor("#0B1220");

    private SharedPreferences prefs;
    private LinearLayout chatBox;
    private ScrollView scroll;
    private TextView status;
    private EditText input;
    private Button mic;
    private Switch sw;
    private SpeechRecognizer recognizer;
    private boolean updating = false;

    private final AmoService.Listener lis = new AmoService.Listener() {
        @Override
        public void onMessage(final String role, final String text) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (chatBox != null) addBubble(role, text);
                }
            });
        }

        @Override
        public void onStatus(final String s) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (status != null) status.setText(s);
                }
            });
        }
    };

    // ================== lifecycle ==================
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("amo", MODE_PRIVATE);
        AmoService.initTts(this);
        if (isLicensed()) {
            showMain();
        } else {
            showActivation();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (chatBox != null) {
            rebuildChat();
            AmoService.listener = lis;
            setSwitch(AmoService.running);
            if (mic != null) mic.setEnabled(!AmoService.running);
        }
    }

    @Override
    protected void onPause() {
        if (AmoService.listener == lis) AmoService.listener = null;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (recognizer != null) recognizer.destroy();
        super.onDestroy();
    }

    // ================== helpers ==================
    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private TextView label(String text, int size, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(size);
        t.setTextColor(color);
        return t;
    }

    private void copy(String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("amo", text));
        Toast.makeText(this, "کاپی ہو گیا", Toast.LENGTH_SHORT).show();
    }

    // ================== license (device lock) ==================
    private String deviceId() {
        String id = prefs.getString("did", null);
        if (id == null) {
            String u = UUID.randomUUID().toString().replace("-", "").toUpperCase();
            id = "AMO-" + u.substring(0, 4) + "-" + u.substring(4, 8) + "-" + u.substring(8, 12);
            prefs.edit().putString("did", id).apply();
        }
        return id;
    }

    private PublicKey pubKey() throws Exception {
        byte[] b = Base64.decode(OWNER_PUBLIC_KEY, Base64.DEFAULT);
        return KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(b));
    }

    private boolean verifyCode(String did, String code) {
        try {
            String c = code.trim();
            int dot = c.indexOf('.');
            if (dot < 1) return false;
            long expiry = Long.parseLong(c.substring(0, dot));
            String sig = c.substring(dot + 1);
            if (expiry != 0 && expiry < System.currentTimeMillis() / 86400000L) return false;
            Signature s = Signature.getInstance("SHA256withECDSA");
            s.initVerify(pubKey());
            s.update((did + "|" + expiry).getBytes("UTF-8"));
            return s.verify(Base64.decode(sig, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING));
        } catch (Exception e) {
            return false;
        }
    }

    private String makeCode(String did, int days) throws Exception {
        String pk = prefs.getString("owner_priv", "");
        PrivateKey priv = KeyFactory.getInstance("EC")
                .generatePrivate(new PKCS8EncodedKeySpec(Base64.decode(pk, Base64.DEFAULT)));
        long expiry = days <= 0 ? 0 : System.currentTimeMillis() / 86400000L + days;
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(priv);
        s.update((did + "|" + expiry).getBytes("UTF-8"));
        String sig = Base64.encodeToString(s.sign(), Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        return expiry + "." + sig;
    }

    private boolean isOwner() {
        try {
            String pk = prefs.getString("owner_priv", "");
            if (pk.isEmpty()) return false;
            return verifyCode("TEST", makeCode("TEST", 0));
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isLicensed() {
        if (isOwner()) return true;
        return verifyCode(deviceId(), prefs.getString("lic", ""));
    }

    // ================== activation screen ==================
    private void showActivation() {
        chatBox = null;
        status = null;
        LinearLayout root = column();
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(dp(20), dp(30), dp(20), dp(30));
        root.setBackgroundColor(BG);

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_amo);
        logo.setLayoutParams(new LinearLayout.LayoutParams(dp(150), dp(150)));
        root.addView(logo);

        TextView t1 = label("یہ AMO AI آپ کے موبائل پر ابھی فعال نہیں ہے", 19, Color.WHITE);
        t1.setGravity(Gravity.CENTER);
        t1.setPadding(0, dp(18), 0, dp(10));
        root.addView(t1);

        TextView t2 = label("آپ کی ڈیوائس ID:", 16, Color.parseColor("#B0BEC5"));
        root.addView(t2);

        TextView idView = label(deviceId(), 22, Color.parseColor("#FFD54F"));
        idView.setTextIsSelectable(true);
        idView.setPadding(0, dp(6), 0, dp(6));
        root.addView(idView);

        Button copyId = new Button(this);
        copyId.setText("📋 ID کاپی کریں");
        copyId.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copy(deviceId());
            }
        });
        root.addView(copyId);

        TextView help = label("یہ ID مالک (امان اللہ ہالو) کو بھیجیں۔ وہ آپ کو ایکٹیویشن کوڈ دیں گے، اسے نیچے پیسٹ کریں۔", 15, Color.WHITE);
        help.setGravity(Gravity.CENTER);
        help.setPadding(0, dp(16), 0, dp(10));
        root.addView(help);

        final EditText codeIn = new EditText(this);
        codeIn.setHint("ایکٹیویشن کوڈ یہاں پیسٹ کریں");
        codeIn.setHintTextColor(Color.GRAY);
        codeIn.setTextColor(Color.WHITE);
        root.addView(codeIn, new LinearLayout.LayoutParams(MATCH, WRAP));

        final TextView msg = label("", 16, Color.parseColor("#FF8A80"));
        msg.setGravity(Gravity.CENTER);

        Button activate = new Button(this);
        activate.setText("✅ فعال کریں");
        activate.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String code = codeIn.getText().toString().trim();
                if (verifyCode(deviceId(), code)) {
                    prefs.edit().putString("lic", code).apply();
                    showMain();
                } else {
                    msg.setText("کوڈ درست نہیں ہے یا اس کی میعاد ختم ہو گئی");
                }
            }
        });
        root.addView(activate);
        root.addView(msg);

        Button owner = new Button(this);
        owner.setText("👑 Owner");
        owner.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showOwnerDialog();
            }
        });
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(WRAP, WRAP);
        olp.topMargin = dp(30);
        root.addView(owner, olp);

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        sv.addView(root);
        setContentView(sv);
    }

    // ================== owner tools ==================
    private void showOwnerDialog() {
        final AlertDialog[] dlg = new AlertDialog[1];
        LinearLayout box = column();
        box.setPadding(dp(18), dp(12), dp(18), dp(6));

        if (!isOwner()) {
            box.addView(label("Owner key لگائیں (صرف مالک کے لیے)", 17, Color.BLACK));
            final EditText keyIn = new EditText(this);
            keyIn.setHint("Owner key یہاں پیسٹ کریں");
            keyIn.setMinLines(3);
            keyIn.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            box.addView(keyIn, new LinearLayout.LayoutParams(MATCH, WRAP));
            Button save = new Button(this);
            save.setText("محفوظ کریں");
            save.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    String pk = keyIn.getText().toString().replaceAll("\\s", "");
                    prefs.edit().putString("owner_priv", pk).apply();
                    if (isOwner()) {
                        Toast.makeText(MainActivity.this, "مالک فعال ہو گیا", Toast.LENGTH_LONG).show();
                        dlg[0].dismiss();
                        showMain();
                    } else {
                        prefs.edit().remove("owner_priv").apply();
                        Toast.makeText(MainActivity.this, "key درست نہیں ہے", Toast.LENGTH_LONG).show();
                    }
                }
            });
            box.addView(save);
        } else {
            box.addView(label("کسی کے لیے ایکٹیویشن کوڈ بنائیں", 17, Color.BLACK));
            final EditText devIn = new EditText(this);
            devIn.setHint("اس کی Device ID (AMO-XXXX-XXXX-XXXX)");
            devIn.setSingleLine(true);
            box.addView(devIn, new LinearLayout.LayoutParams(MATCH, WRAP));
            final EditText daysIn = new EditText(this);
            daysIn.setHint("کتنے دن؟ (0 = ہمیشہ)");
            daysIn.setInputType(InputType.TYPE_CLASS_NUMBER);
            daysIn.setText("0");
            box.addView(daysIn, new LinearLayout.LayoutParams(MATCH, WRAP));
            final TextView codeOut = label("", 14, Color.parseColor("#1B5E20"));
            codeOut.setTextIsSelectable(true);
            codeOut.setPadding(0, dp(10), 0, dp(10));
            Button gen = new Button(this);
            gen.setText("کوڈ بنائیں اور کاپی کریں");
            gen.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    try {
                        String did = devIn.getText().toString().trim().toUpperCase();
                        if (did.isEmpty()) {
                            Toast.makeText(MainActivity.this, "پہلے Device ID لکھیں", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        int days = 0;
                        try {
                            days = Integer.parseInt(daysIn.getText().toString().trim());
                        } catch (Exception ignored) {
                        }
                        String code = makeCode(did, days);
                        codeOut.setText(code);
                        copy(code);
                    } catch (Exception e) {
                        Toast.makeText(MainActivity.this, "کوڈ نہیں بن سکا", Toast.LENGTH_LONG).show();
                    }
                }
            });
            box.addView(gen);
            box.addView(codeOut);
        }

        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        dlg[0] = new AlertDialog.Builder(this)
                .setView(sv)
                .setPositiveButton("بند کریں", null)
                .show();
    }

    // ================== main chat screen ==================
    private void showMain() {
        LinearLayout root = column();
        root.setBackgroundColor(BG);
        root.setPadding(dp(12), dp(28), dp(12), dp(8));

        // header
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_amo);
        head.addView(logo, new LinearLayout.LayoutParams(dp(48), dp(48)));

        TextView title = label("  AMO AI", 22, Color.parseColor("#FFD54F"));
        head.addView(title, new LinearLayout.LayoutParams(0, WRAP, 1f));

        if (isOwner()) {
            Button crown = new Button(this);
            crown.setText("👑");
            crown.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showOwnerDialog();
                }
            });
            head.addView(crown, new LinearLayout.LayoutParams(WRAP, WRAP));
        }

        sw = new Switch(this);
        sw.setText("Always ON ");
        sw.setTextColor(Color.WHITE);
        head.addView(sw, new LinearLayout.LayoutParams(WRAP, WRAP));
        root.addView(head, new LinearLayout.LayoutParams(MATCH, WRAP));

        status = label("", 14, Color.parseColor("#B0BEC5"));
        status.setPadding(dp(4), dp(4), dp(4), dp(4));
        root.addView(status, new LinearLayout.LayoutParams(MATCH, WRAP));

        // chat area
        chatBox = column();
        scroll = new ScrollView(this);
        scroll.addView(chatBox);
        root.addView(scroll, new LinearLayout.LayoutParams(MATCH, 0, 1f));

        // voice option
        CheckBox voice = new CheckBox(this);
        voice.setText("🔊 آواز میں جواب");
        voice.setTextColor(Color.WHITE);
        voice.setChecked(AmoService.voiceOn);
        voice.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                AmoService.voiceOn = on;
            }
        });
        root.addView(voice, new LinearLayout.LayoutParams(WRAP, WRAP));

        // input row
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        input = new EditText(this);
        input.setHint("یہاں لکھیں...");
        input.setHintTextColor(Color.GRAY);
        input.setTextColor(Color.WHITE);
        input.setMaxLines(4);
        row.addView(input, new LinearLayout.LayoutParams(0, WRAP, 1f));

        Button send = new Button(this);
        send.setText("➤");
        send.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String t = input.getText().toString().trim();
                if (t.isEmpty()) return;
                input.setText("");
                AmoService.handleText(MainActivity.this, t, AmoService.voiceOn, null);
            }
        });
        row.addView(send, new LinearLayout.LayoutParams(WRAP, WRAP));

        mic = new Button(this);
        mic.setText("🎤");
        mic.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (hasMic()) {
                    startManualListen();
                } else {
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
                }
            }
        });
        row.addView(mic, new LinearLayout.LayoutParams(WRAP, WRAP));
        root.addView(row, new LinearLayout.LayoutParams(MATCH, WRAP));

        setContentView(root);

        synchronized (AmoService.history) {
            if (AmoService.history.isEmpty()) {
                AmoService.history.add(new String[]{"a",
                        "السلام علیکم! میں AMO AI ہوں۔ آپ مجھ سے لکھ کر یا بول کر بات کر سکتے ہیں۔ Always ON کر کے صرف AMO کہہ کر بھی بلا سکتے ہیں۔"});
            }
        }

        sw.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                if (updating) return;
                if (on) {
                    if (hasMic()) {
                        startAlways();
                    } else {
                        setSwitch(false);
                        if (Build.VERSION.SDK_INT >= 33) {
                            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO,
                                    Manifest.permission.POST_NOTIFICATIONS}, 2);
                        } else {
                            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 2);
                        }
                    }
                } else {
                    stopAlways();
                }
            }
        });

        rebuildChat();
        AmoService.listener = lis;
        setSwitch(AmoService.running);
        mic.setEnabled(!AmoService.running);
    }

    private void rebuildChat() {
        chatBox.removeAllViews();
        List<String[]> list = AmoService.snapshot();
        for (String[] m : list) addBubble(m[0], m[1]);
    }

    private void addBubble(String role, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(17);
        t.setTextColor(Color.WHITE);
        t.setTextIsSelectable(true);
        t.setPadding(dp(14), dp(10), dp(14), dp(10));
        t.setMaxWidth(getResources().getDisplayMetrics().widthPixels * 8 / 10);
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(16));
        g.setColor(role.equals("u") ? 0xFF1E5FA8 : role.equals("a") ? 0xFF5B2A86 : 0xFF8A2A2A);
        t.setBackground(g);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP, WRAP);
        lp.setMargins(0, dp(4), 0, dp(4));
        lp.gravity = role.equals("u") ? Gravity.END : Gravity.START;
        chatBox.addView(t, lp);
        scroll.post(new Runnable() {
            @Override
            public void run() {
                scroll.fullScroll(View.FOCUS_DOWN);
            }
        });
    }

    // ================== Always ON ==================
    private void setSwitch(boolean on) {
        if (sw == null) return;
        updating = true;
        sw.setChecked(on);
        updating = false;
    }

    private boolean hasMic() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void startAlways() {
        Intent i = new Intent(this, AmoService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(i);
        } else {
            startService(i);
        }
        setSwitch(true);
        mic.setEnabled(false);
        Toast.makeText(this, "Always ON چالو۔ AMO کہہ کر بلائیں", Toast.LENGTH_LONG).show();
    }

    private void stopAlways() {
        stopService(new Intent(this, AmoService.class));
        setSwitch(false);
        mic.setEnabled(true);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        super.onRequestPermissionsResult(code, p, r);
        if (!hasMic()) {
            if (status != null) status.setText("مائک کی اجازت ضروری ہے");
            return;
        }
        if (code == 2) {
            startAlways();
        } else if (code == 1) {
            startManualListen();
        }
    }

    // ================== mic button (ek baar sunna) ==================
    private void startManualListen() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            status.setText("اس فون میں آواز پہچاننے کی سروس موجود نہیں");
            return;
        }
        if (recognizer != null) recognizer.destroy();
        recognizer = SpeechRecognizer.createSpeechRecognizer(this);
        recognizer.setRecognitionListener(new RecognitionListener() {
            public void onReadyForSpeech(Bundle p) { status.setText("سن رہی ہوں..."); }
            public void onBeginningOfSpeech() {}
            public void onRmsChanged(float v) {}
            public void onBufferReceived(byte[] b) {}
            public void onEndOfSpeech() {}
            public void onEvent(int t, Bundle p) {}
            public void onPartialResults(Bundle p) {}
            public void onError(int e) { status.setText("سمجھ نہیں آیا، دوبارہ بولیں"); }
            public void onResults(Bundle res) {
                ArrayList<String> list = res.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                if (list != null && !list.isEmpty()) {
                    AmoService.handleText(MainActivity.this, list.get(0), AmoService.voiceOn, null);
                }
            }
        });
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ur-PK");
        recognizer.startListening(i);
    }
}
