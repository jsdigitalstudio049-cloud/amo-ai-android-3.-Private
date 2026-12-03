package com.amoai.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.graphics.PixelFormat;
import android.net.Uri;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.telephony.TelephonyManager;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.util.Base64;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Scanner;
import org.json.JSONArray;
import org.json.JSONObject;

public class AmoService extends Service {

    public interface Listener {
        void onMessage(String role, String text);
        void onStatus(String status);
    }

    // ===== shared state (MainActivity bhi isay istemal karti hai) =====
    public static final List<String[]> history = new ArrayList<String[]>();
    public static volatile Listener listener = null;
    public static volatile boolean running = false;
    public static volatile boolean voiceOn = true;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static TextToSpeech tts;
    private static volatile boolean ttsReady = false;
    private static volatile long geminiTtsSkipUntil = 0;

    private static final String SYSTEM =
            "تم AMO AI ہو، ایک خوش مزاج لڑکی کی آواز والی ذاتی اسسٹنٹ۔ تمہیں امان اللہ ہالو نے بنایا ہے۔ "
            + "ہنس کر، پیار سے اور دوستانہ انداز میں بات کرو۔ "
            + "ہمیشہ آسان اردو میں مختصر جواب دو، زیادہ سے زیادہ دو تین جملے۔ "
            + "کوئی ستارہ، ہیش، ایموجی یا فارمیٹنگ استعمال نہ کرو، صرف سادہ جملے۔";

    private static final String[] MODELS = {
            "gemini-flash-lite-latest",
            "gemini-3.5-flash-lite",
            "gemini-flash-latest",
            "gemini-3.6-flash",
            "gemini-2.5-flash-lite"
    };

    private static final String[] TTS_MODELS = {
            "gemini-3.8-flash-tts",
            "gemini-3.1-flash-tts-preview",
            "gemini-2.5-flash-preview-tts"
    };

    private static final String VOICE = "Sulafat";
    private static final String STYLE =
            "Speak in a warm, cheerful, smiling and friendly young woman's voice, in natural Urdu";

    private static final String[] WAKE = {
            "amo", "emo", "amu", "امو", "آمو", "ایمو", "اے ایم او", "ام او"
    };

    // ===== messages =====
    public static List<String[]> snapshot() {
        synchronized (history) {
            return new ArrayList<String[]>(history);
        }
    }

    public static void addMessage(String role, String text) {
        synchronized (history) {
            history.add(new String[]{role, text});
        }
        Listener l = listener;
        if (l != null) l.onMessage(role, text);
    }

    private static void status(String s) {
        Listener l = listener;
        if (l != null) l.onStatus(s);
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (Exception ignored) {
        }
    }

    // ===== network =====
    private static String[] post(String model, byte[] payload, int readTimeout) throws Exception {
        URL url = new URL("https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent");
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setRequestMethod("POST");
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("x-goog-api-key", BuildConfig.GEMINI_KEY);
        c.setConnectTimeout(10000);
        c.setReadTimeout(readTimeout);
        c.setDoOutput(true);
        OutputStream os = c.getOutputStream();
        os.write(payload);
        os.close();
        int code = c.getResponseCode();
        InputStream is = code < 400 ? c.getInputStream() : c.getErrorStream();
        String resp = "";
        if (is != null) {
            Scanner sc = new Scanner(is, "UTF-8").useDelimiter("\\A");
            resp = sc.hasNext() ? sc.next() : "";
        }
        return new String[]{String.valueOf(code), resp};
    }

    private static String extractText(String resp) {
        try {
            JSONArray parts = new JSONObject(resp).getJSONArray("candidates")
                    .getJSONObject(0).getJSONObject("content").getJSONArray("parts");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.length(); i++) {
                JSONObject p = parts.getJSONObject(i);
                if (p.optBoolean("thought", false)) continue;
                sb.append(p.optString("text", ""));
            }
            return sb.toString().replace("*", "").replace("#", "").trim();
        } catch (Exception e) {
            return null;
        }
    }

    private static String shortError(String resp) {
        try {
            String m = new JSONObject(resp).getJSONObject("error").optString("message", "");
            return m.length() > 80 ? m.substring(0, 80) : m;
        } catch (Exception e) {
            return "";
        }
    }

    private static JSONArray buildContents() throws Exception {
        List<String[]> copy = snapshot();
        JSONArray arr = new JSONArray();
        int start = Math.max(0, copy.size() - 8);
        JSONObject last = null;
        String lastRole = "";
        for (int i = start; i < copy.size(); i++) {
            String[] m = copy.get(i);
            if (m[0].equals("e")) continue;
            String role = m[0].equals("u") ? "user" : "model";
            if (last != null && lastRole.equals(role)) {
                JSONObject p = last.getJSONArray("parts").getJSONObject(0);
                p.put("text", p.getString("text") + "\n" + m[1]);
            } else {
                last = new JSONObject().put("role", role).put("parts",
                        new JSONArray().put(new JSONObject().put("text", m[1])));
                arr.put(last);
                lastRole = role;
            }
        }
        if (arr.length() > 0 && !arr.getJSONObject(0).getString("role").equals("user")) {
            arr.remove(0);
        }
        return arr;
    }

    // ===== AI dimaagh =====
    private static String[] think() {
        String key = BuildConfig.GEMINI_KEY;
        if (key == null || key.isEmpty()) {
            return new String[]{"0", "Gemini کی key نہیں ملی۔ GitHub Secret چیک کریں"};
        }
        String lastError = "";
        try {
            JSONObject sys = new JSONObject().put("parts",
                    new JSONArray().put(new JSONObject().put("text", SYSTEM)));
            JSONObject body = new JSONObject()
                    .put("system_instruction", sys)
                    .put("contents", buildContents());
            byte[] payload = body.toString().getBytes("UTF-8");

            for (String model : MODELS) {
                for (int attempt = 0; attempt < 2; attempt++) {
                    try {
                        String[] r = post(model, payload, 20000);
                        int code = Integer.parseInt(r[0]);
                        if (code == 200) {
                            String t = extractText(r[1]);
                            if (t != null && !t.isEmpty()) {
                                return new String[]{"1", t};
                            }
                            lastError = model + " خالی جواب";
                            break;
                        }
                        lastError = model + " کوڈ " + code + " " + shortError(r[1]);
                        if (code == 401 || code == 403) {
                            return new String[]{"0", "Gemini نے key قبول نہیں کی، کوڈ " + code};
                        }
                        if (code == 429 || code >= 500) {
                            pause(1200);
                            continue;
                        }
                        break;
                    } catch (Exception e) {
                        lastError = model + " " + e.getClass().getSimpleName();
                        pause(1200);
                    }
                }
            }
        } catch (Exception e) {
            lastError = e.getClass().getSimpleName();
        }
        return new String[]{"0", "AI سے رابطہ نہیں ہو سکا: " + lastError};
    }

    // ===== phone ke seedhe hukm =====
    private static volatile String[] pendingCall = null;
    private static View overlayView = null;

    private static final String[][] ALIAS = {
            {"واٹس ایپ", "whatsapp"}, {"وٹس ایپ", "whatsapp"}, {"واٹس اپ", "whatsapp"},
            {"وٹس اپ", "whatsapp"}, {"واٹسایپ", "whatsapp"}, {"وٹسایپ", "whatsapp"},
            {"بزنس", "business"}, {"فیس بک", "facebook"}, {"فیسبک", "facebook"},
            {"یوٹیوب", "youtube"}, {"یو ٹیوب", "youtube"}, {"انسٹاگرام", "instagram"},
            {"انسٹا گرام", "instagram"}, {"ٹک ٹاک", "tiktok"}, {"ٹکٹاک", "tiktok"},
            {"کیمرہ", "camera"}, {"کیمرا", "camera"}, {"گیلری", "gallery"},
            {"سیٹنگز", "settings"}, {"سیٹنگ", "settings"}, {"کروم", "chrome"},
            {"کیلکولیٹر", "calculator"}, {"جی میل", "gmail"}, {"میپس", "maps"},
            {"نقشہ", "maps"}, {"سنیپ چیٹ", "snapchat"}, {"ٹیلیگرام", "telegram"},
            {"ٹیلی گرام", "telegram"}, {"مسنجر", "messenger"}, {"پلے اسٹور", "playstore"},
            {"ایزی پیسہ", "easypaisa"}, {"ایزی پیسا", "easypaisa"}, {"جاز کیش", "jazzcash"},
            {"گھڑی", "clock"}, {"میسجز", "messages"}, {"پیغامات", "messages"},
            {"فون", "phone"}
    };

    private static boolean has(Context c, String perm) {
        return c.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }

    public static void needPermissions(Context app) {
        Intent i = new Intent(app, PermissionsActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            app.startActivity(i);
        } catch (Exception ignored) {
        }
        try {
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            String ch = "amo_perm";
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(ch, "AMO AI اجازتیں",
                        NotificationManager.IMPORTANCE_HIGH));
            }
            PendingIntent pi = PendingIntent.getActivity(app, 1, i,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(app, ch)
                    : new Notification.Builder(app);
            Notification n = b.setContentTitle("AMO AI")
                    .setContentText("اجازتیں دینے کے لیے یہاں دبائیں")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build();
            nm.notify(2, n);
        } catch (Exception ignored) {
        }
    }

    public static boolean permissionsMissing(Context c) {
        return !has(c, Manifest.permission.READ_SMS)
                || !has(c, Manifest.permission.READ_CONTACTS)
                || !has(c, Manifest.permission.READ_PHONE_STATE)
                || !has(c, Manifest.permission.READ_CALL_LOG)
                || !has(c, Manifest.permission.CALL_PHONE)
                || !Settings.canDrawOverlays(c);
    }

    // chhota 1x1 invisible window: is se Android background se app kholne deta hai
    public static void ensureOverlay(final Context app) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (overlayView != null || !Settings.canDrawOverlays(app)) return;
                    WindowManager wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
                    View v = new View(app);
                    int type = Build.VERSION.SDK_INT >= 26
                            ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                            : WindowManager.LayoutParams.TYPE_PHONE;
                    WindowManager.LayoutParams p = new WindowManager.LayoutParams(1, 1, type,
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                    | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                            PixelFormat.TRANSLUCENT);
                    p.gravity = Gravity.TOP | Gravity.START;
                    wm.addView(v, p);
                    overlayView = v;
                } catch (Exception ignored) {
                }
            }
        });
    }

    public static void removeOverlay(final Context app) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (overlayView != null) {
                        WindowManager wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
                        wm.removeView(overlayView);
                        overlayView = null;
                    }
                } catch (Exception ignored) {
                }
            }
        });
    }

    private static boolean readyToLaunch(Context app) {
        if (!Settings.canDrawOverlays(app)) {
            needPermissions(app);
            return false;
        }
        ensureOverlay(app);
        pause(300);
        return true;
    }

    private static String contactName(Context app, String number) {
        if (number == null || number.trim().isEmpty()) return "نامعلوم نمبر";
        if (!has(app, Manifest.permission.READ_CONTACTS)) return number;
        Cursor c = null;
        try {
            Uri u = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number));
            c = app.getContentResolver().query(u,
                    new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null);
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return number;
    }

    private static String[] findContact(Context app, String name) {
        Cursor c = null;
        try {
            Uri u = Uri.withAppendedPath(ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI, Uri.encode(name));
            c = app.getContentResolver().query(u, new String[]{
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER}, null, null, null);
            if (c != null && c.moveToFirst()) return new String[]{c.getString(0), c.getString(1)};
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return null;
    }

    private static String readSms(Context app) {
        if (!has(app, Manifest.permission.READ_SMS)) {
            needPermissions(app);
            return "پیغامات پڑھنے کی اجازت چاہیے۔ اجازتیں اسکرین کھول رہی ہوں";
        }
        Cursor c = null;
        try {
            c = app.getContentResolver().query(Uri.parse("content://sms/inbox"),
                    new String[]{"address", "body", "date"}, null, null, "date DESC LIMIT 3");
            String[] ord = {"تازہ ترین", "دوسرا", "تیسرا"};
            StringBuilder sb = new StringBuilder();
            int n = 0;
            while (c != null && c.moveToNext() && n < 3) {
                String addr = c.getString(0);
                String body = c.getString(1);
                if (body == null) body = "";
                if (body.length() > 140) body = body.substring(0, 140);
                sb.append(ord[n]).append(" پیغام ").append(contactName(app, addr))
                        .append(" کی طرف سے: ").append(body).append("۔ ");
                n++;
            }
            if (n == 0) return "ان باکس میں کوئی پیغام نہیں ملا";
            return sb.toString().trim();
        } catch (Exception e) {
            return "پیغامات نہیں پڑھ سکی";
        } finally {
            if (c != null) c.close();
        }
    }

    private static String placeCall(Context app, String name, String number) {
        if (!has(app, Manifest.permission.CALL_PHONE)) {
            needPermissions(app);
            return "کال کے لیے اجازت چاہیے۔ اجازتیں اسکرین کھول رہی ہوں";
        }
        if (!readyToLaunch(app)) {
            return "کال لگانے کے لیے اجازت چاہیے۔ اجازتیں اسکرین کھول رہی ہوں";
        }
        try {
            Intent i = new Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(number)));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            app.startActivity(i);
            return name + " کو کال لگا رہی ہوں";
        } catch (Exception e) {
            return "کال نہیں لگ سکی";
        }
    }

    private static String normalize(String text) {
        String q = text.toLowerCase(Locale.ROOT);
        for (String[] a : ALIAS) q = q.replace(a[0], a[1]);
        return q.replace(" ", "");
    }

    // sab se lambe naam wali milti-julti app dhoondta hai
    private static String[] findApp(Context app, String spoken) {
        String q = normalize(spoken);
        PackageManager pm = app.getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN);
        main.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> list = pm.queryIntentActivities(main, 0);
        String bestPkg = null;
        String bestLabel = "";
        int bestLen = 0;
        for (ResolveInfo ri : list) {
            String label = String.valueOf(ri.loadLabel(pm));
            String l = label.toLowerCase(Locale.ROOT).replace(" ", "");
            if (l.length() < 3) continue;
            if (q.contains(l) && l.length() > bestLen) {
                bestLen = l.length();
                bestPkg = ri.activityInfo.packageName;
                bestLabel = label;
            }
        }
        return bestPkg == null ? null : new String[]{bestPkg, bestLabel};
    }

    private static boolean isNo(String text, String lower) {
        return text.contains("نہیں") || text.contains("کینسل") || lower.contains("cancel")
                || text.contains("رہنے دو") || text.contains("مت");
    }

    private static boolean isYes(String text, String lower) {
        return text.contains("ہاں") || text.contains("جی") || lower.contains("yes")
                || text.contains("ٹھیک") || text.contains("اوکے") || lower.contains("ok");
    }

    private static String localCommand(Context app, String text) {
        String lower = text.toLowerCase(Locale.ROOT);

        // kisi ko call lagane se pehle "haan / nahi" ka jawab
        String[] pc = pendingCall;
        if (pc != null) {
            pendingCall = null;
            if (isNo(text, lower)) return "ٹھیک ہے، کال نہیں لگاتی";
            if (isYes(text, lower)) return placeCall(app, pc[0], pc[1]);
        }

        if (text.contains("کس نے بنایا") || text.contains("کس نے تخلیق")) {
            return "مجھے امان اللہ ہالو نے بنایا ہے";
        }

        // SMS parhna
        boolean mentionsSms = lower.contains("sms") || text.contains("ایس ایم ایس");
        boolean mentionsMsg = mentionsSms || text.contains("میسج") || text.contains("پیغام")
                || text.contains("ٹیکسٹ");
        boolean readWord = text.contains("پڑھ") || text.contains("دیکھ") || text.contains("سنا")
                || text.contains("کس") || text.contains("آیا") || text.contains("آئے")
                || text.contains("نیا") || text.contains("تازہ") || lower.contains("read")
                || lower.contains("check");
        boolean waWord = lower.contains("whatsapp") || text.contains("واٹس") || text.contains("وٹس");
        if (mentionsMsg && readWord && (!waWord || mentionsSms)) {
            return readSms(app);
        }

        // call lagana
        boolean callWord = text.contains("کال کر") || text.contains("کال ملا") || text.contains("کال لگا")
                || text.contains("فون کر") || text.contains("فون ملا") || text.contains("فون لگا")
                || lower.contains("call ");
        if (callWord) {
            String name = " " + text + " ";
            String[] stop = {"فون کرو", "فون کریں", "فون ملاؤ", "فون لگاؤ", "کال کرو", "کال کریں",
                    "کال ملاؤ", "کال لگاؤ", "کر دو", "پلیز", "فون", "کال", "ملاؤ", "لگاؤ", "کرو",
                    "کریں", "call", "Call", " کو "};
            for (String s : stop) name = name.replace(s, " ");
            name = name.trim().replaceAll("\\s+", " ");
            if (name.isEmpty()) return "کس کو کال کروں؟ نام بتائیں";
            String digits = name.replace(" ", "");
            if (digits.matches("\\+?[0-9]{5,15}")) {
                pendingCall = new String[]{digits, digits};
                return digits + " کو کال لگاؤں؟ ہاں بولیں";
            }
            if (!has(app, Manifest.permission.READ_CONTACTS)) {
                needPermissions(app);
                return "رابطے دیکھنے کی اجازت چاہیے۔ اجازتیں اسکرین کھول رہی ہوں";
            }
            String[] c = findContact(app, name);
            if (c == null) return name + " کے نام سے رابطہ نہیں ملا";
            pendingCall = new String[]{c[0], c[1]};
            return c[0] + " کو کال لگاؤں؟ ہاں بولیں";
        }

        // koi bhi app kholna
        boolean openWord = text.contains("کھول") || lower.contains("open") || text.contains("اوپن")
                || text.contains("جاؤ") || text.contains("جاو") || text.contains("چلاؤ")
                || text.contains("چلاو") || lower.contains("launch");
        if (openWord) {
            String[] found = findApp(app, text);
            if (found != null) {
                if (!readyToLaunch(app)) {
                    return "ایپ کھولنے کے لیے اجازت چاہیے۔ اجازتیں اسکرین کھول رہی ہوں";
                }
                Intent launch = app.getPackageManager().getLaunchIntentForPackage(found[0]);
                if (launch == null) return found[1] + " نہیں کھل سکی";
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    app.startActivity(launch);
                    return found[1] + " کھول رہی ہوں";
                } catch (Exception e) {
                    return found[1] + " نہیں کھل سکی";
                }
            }
        }
        return null;
    }

    // ===== ek hukm sambhalna (chat aur Always ON dono yahi istemal karte hain) =====
    public static void handleText(final Context ctx, final String text, final boolean speak, final Runnable done) {
        final Context app = ctx.getApplicationContext();
        addMessage("u", text);
        status("سوچ رہی ہوں...");
        new Thread(new Runnable() {
            @Override
            public void run() {
                String reply = localCommand(app, text);
                boolean ok = true;
                if (reply == null) {
                    String[] r = think();
                    ok = r[0].equals("1");
                    reply = r[1];
                }
                addMessage(ok ? "a" : "e", reply);
                status("");
                if (speak) {
                    speakBlocking(app, ok ? reply : "AI سے رابطہ نہیں ہو سکا");
                }
                if (done != null) MAIN.post(done);
            }
        }).start();
    }

    // ===== awaaz =====
    public static void initTts(Context ctx) {
        ensureTts(ctx.getApplicationContext());
    }

    private static synchronized void ensureTts(Context app) {
        if (tts != null) return;
        tts = new TextToSpeech(app, new TextToSpeech.OnInitListener() {
            @Override
            public void onInit(int s) {
                if (s == TextToSpeech.SUCCESS && tts != null) {
                    int r = tts.setLanguage(new Locale("ur", "PK"));
                    ttsReady = (r != TextToSpeech.LANG_MISSING_DATA
                            && r != TextToSpeech.LANG_NOT_SUPPORTED);
                    tts.setSpeechRate(0.95f);
                    tts.setPitch(1.1f);
                }
            }
        });
    }

    private static void speakBlocking(final Context app, String text) {
        if (text == null || text.trim().isEmpty()) return;
        status("بول رہی ہوں...");
        boolean done = false;
        if (System.currentTimeMillis() >= geminiTtsSkipUntil) {
            done = speakGemini(text);
            if (!done) geminiTtsSkipUntil = System.currentTimeMillis() + 60000;
        }
        if (!done) {
            if (tts == null) {
                MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        ensureTts(app);
                    }
                });
            }
            for (int i = 0; i < 40 && !ttsReady; i++) pause(100);
            if (ttsReady && tts != null) {
                tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "amo");
                pause(500);
                for (int i = 0; i < 200 && tts.isSpeaking(); i++) pause(100);
            }
        }
    }

    private static boolean speakGemini(String text) {
        String t = text.length() > 500 ? text.substring(0, 500) : text;
        for (String model : TTS_MODELS) {
            try {
                JSONObject part = new JSONObject();
                if (model.startsWith("gemini-3.8")) {
                    part.put("text", t);
                    part.put("speech_metadata", new JSONObject().put("style", STYLE));
                } else {
                    part.put("text", STYLE + ": " + t);
                }
                JSONObject speech = new JSONObject().put("voiceConfig",
                        new JSONObject().put("prebuiltVoiceConfig",
                                new JSONObject().put("voiceName", VOICE)));
                JSONObject gen = new JSONObject()
                        .put("responseModalities", new JSONArray().put("AUDIO"))
                        .put("speechConfig", speech);
                JSONObject body = new JSONObject()
                        .put("contents", new JSONArray().put(
                                new JSONObject().put("parts", new JSONArray().put(part))))
                        .put("generationConfig", gen);

                String[] r = post(model, body.toString().getBytes("UTF-8"), 30000);
                if (!r[0].equals("200")) continue;

                JSONArray parts = new JSONObject(r[1]).getJSONArray("candidates")
                        .getJSONObject(0).getJSONObject("content").getJSONArray("parts");
                for (int i = 0; i < parts.length(); i++) {
                    JSONObject p = parts.getJSONObject(i);
                    JSONObject inline = p.optJSONObject("inlineData");
                    if (inline == null) inline = p.optJSONObject("inline_data");
                    if (inline == null) continue;
                    String b64 = inline.optString("data", "");
                    if (b64.isEmpty()) continue;
                    String mime = inline.optString("mimeType", inline.optString("mime_type", ""));
                    byte[] raw = Base64.decode(b64, Base64.DEFAULT);
                    if (playAudio(raw, mime)) return true;
                }
            } catch (Exception e) {
                // agla model try karo
            }
        }
        return false;
    }

    private static boolean playAudio(byte[] b, String mime) {
        try {
            int rate = 24000;
            int ri = mime.indexOf("rate=");
            if (ri >= 0) {
                try {
                    rate = Integer.parseInt(mime.substring(ri + 5).replaceAll("[^0-9].*$", ""));
                } catch (Exception ignored) {
                }
            }
            byte[] pcm = b;
            if (b.length > 44 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F') {
                rate = (b[24] & 0xff) | ((b[25] & 0xff) << 8) | ((b[26] & 0xff) << 16) | ((b[27] & 0xff) << 24);
                int pos = 12;
                while (pos + 8 <= b.length) {
                    int size = (b[pos + 4] & 0xff) | ((b[pos + 5] & 0xff) << 8)
                            | ((b[pos + 6] & 0xff) << 16) | ((b[pos + 7] & 0xff) << 24);
                    if (b[pos] == 'd' && b[pos + 1] == 'a' && b[pos + 2] == 't' && b[pos + 3] == 'a') {
                        int s0 = pos + 8;
                        int len = b.length - s0;
                        if (size > 0 && size < len) len = size;
                        pcm = Arrays.copyOfRange(b, s0, s0 + len);
                        break;
                    }
                    if (size < 0) break;
                    pos += 8 + size;
                }
            }
            if (pcm.length < 2000) return false;

            int minBuf = AudioTrack.getMinBufferSize(rate,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            AudioTrack track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setBufferSizeInBytes(Math.max(minBuf, pcm.length))
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build();
            track.write(pcm, 0, pcm.length);
            track.play();
            long ms = (long) pcm.length * 1000L / (rate * 2L);
            pause(ms + 300);
            track.stop();
            track.release();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ===== Always ON service =====
    private SpeechRecognizer recognizer;
    private volatile boolean busy = false;
    private volatile long conversationUntil = 0;
    private boolean started = false;
    private BroadcastReceiver phoneReceiver;
    private String lastAnnounced = "";

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForegroundCompat();
        if (!started) {
            started = true;
            running = true;
            ensureTts(getApplicationContext());
            ensureOverlay(getApplicationContext());
            registerPhone();
            if (permissionsMissing(getApplicationContext())) {
                postPermissionNudge();
            }
            status("سن رہی ہوں... AMO کہہ کر بلائیں");
            MAIN.post(new Runnable() {
                @Override
                public void run() {
                    startRecognizer();
                }
            });
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        started = false;
        stopRecognizer();
        removeOverlay(getApplicationContext());
        if (phoneReceiver != null) {
            try {
                unregisterReceiver(phoneReceiver);
            } catch (Exception ignored) {
            }
            phoneReceiver = null;
        }
        status("Always ON بند ہے");
        super.onDestroy();
    }

    private void postPermissionNudge() {
        try {
            Context app = getApplicationContext();
            Intent i = new Intent(app, PermissionsActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            String ch = "amo_perm";
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(ch, "AMO AI اجازتیں",
                        NotificationManager.IMPORTANCE_HIGH));
            }
            PendingIntent pi = PendingIntent.getActivity(app, 1, i,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(app, ch)
                    : new Notification.Builder(app);
            Notification n = b.setContentTitle("AMO AI")
                    .setContentText("SMS، کال اور ایپس کے لیے اجازتیں دینے کو یہاں دبائیں")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build();
            nm.notify(2, n);
        } catch (Exception ignored) {
        }
    }

    // aane wali call par naam batana
    private void registerPhone() {
        if (phoneReceiver != null) return;
        phoneReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                String st = intent.getStringExtra(TelephonyManager.EXTRA_STATE);
                if (TelephonyManager.EXTRA_STATE_IDLE.equals(st)) {
                    lastAnnounced = "";
                    return;
                }
                if (!TelephonyManager.EXTRA_STATE_RINGING.equals(st)) return;
                final String number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER);
                if (number == null || number.isEmpty() || number.equals(lastAnnounced)) return;
                lastAnnounced = number;
                final Context app = getApplicationContext();
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        String who = contactName(app, number);
                        speakBlocking(app, who + " کی کال آ رہی ہے");
                    }
                }).start();
            }
        };
        try {
            registerReceiver(phoneReceiver, new IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED));
        } catch (Exception ignored) {
        }
    }

    private void startForegroundCompat() {
        String ch = "amo_listen";
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                    new NotificationChannel(ch, "AMO AI", NotificationManager.IMPORTANCE_LOW));
        }
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, ch)
                : new Notification.Builder(this);
        Notification n = b.setContentTitle("AMO AI")
                .setContentText("Always ON: AMO کہہ کر بلائیں")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } else {
            startForeground(1, n);
        }
    }

    private void restartLater(long ms) {
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                startRecognizer();
            }
        }, ms);
    }

    private void stopRecognizer() {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                if (recognizer != null) {
                    try {
                        recognizer.cancel();
                        recognizer.destroy();
                    } catch (Exception ignored) {
                    }
                    recognizer = null;
                }
            }
        });
    }

    private void startRecognizer() {
        if (!running || busy) return;
        try {
            if (recognizer != null) {
                recognizer.destroy();
                recognizer = null;
            }
            recognizer = SpeechRecognizer.createSpeechRecognizer(this);
            recognizer.setRecognitionListener(new RecognitionListener() {
                public void onReadyForSpeech(Bundle p) {}
                public void onBeginningOfSpeech() {}
                public void onRmsChanged(float v) {}
                public void onBufferReceived(byte[] b) {}
                public void onEndOfSpeech() {}
                public void onEvent(int t, Bundle p) {}
                public void onPartialResults(Bundle p) {}

                public void onError(int error) {
                    if (!running || busy) return;
                    if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                        status("مائک کی اجازت نہیں ملی");
                        stopSelf();
                        return;
                    }
                    long delay = 300;
                    if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) delay = 1500;
                    if (error == SpeechRecognizer.ERROR_NETWORK
                            || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT
                            || error == SpeechRecognizer.ERROR_SERVER) delay = 3000;
                    restartLater(delay);
                }

                public void onResults(Bundle res) {
                    if (!running || busy) return;
                    ArrayList<String> list =
                            res.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    if (list != null && !list.isEmpty()) {
                        onHeard(list.get(0));
                    } else {
                        restartLater(300);
                    }
                }
            });
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ur-PK");
            recognizer.startListening(i);
        } catch (Exception e) {
            restartLater(2000);
        }
    }

    private int[] findWake(String lower) {
        int best = -1;
        int len = 0;
        for (String w : WAKE) {
            int i = lower.indexOf(w);
            if (i >= 0 && (best < 0 || i < best)) {
                best = i;
                len = w.length();
            }
        }
        return best < 0 ? null : new int[]{best, len};
    }

    private void onHeard(String text) {
        String t = text.trim();
        if (t.isEmpty()) {
            restartLater(300);
            return;
        }
        String lower = t.toLowerCase(Locale.ROOT);
        String base = lower.length() == t.length() ? t : lower;
        boolean inWindow = System.currentTimeMillis() < conversationUntil;
        int[] w = findWake(lower);
        String cmd;
        if (w != null) {
            cmd = (base.substring(0, w[0]) + " " + base.substring(w[0] + w[1]))
                    .replaceAll("^[\\s,،.!؟?]+", "").trim();
            if (cmd.isEmpty()) {
                greet();
                return;
            }
        } else if (inWindow) {
            cmd = t;
        } else {
            restartLater(200);
            return;
        }
        runCommand(cmd);
    }

    private void greet() {
        busy = true;
        stopRecognizer();
        final Context app = getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                speakBlocking(app, "جی، بولیے");
                conversationUntil = System.currentTimeMillis() + 12000;
                busy = false;
                restartLater(400);
            }
        }).start();
    }

    private void runCommand(String cmd) {
        busy = true;
        stopRecognizer();
        handleText(getApplicationContext(), cmd, true, new Runnable() {
            @Override
            public void run() {
                conversationUntil = System.currentTimeMillis() + 10000;
                busy = false;
                restartLater(500);
            }
        });
    }
}
