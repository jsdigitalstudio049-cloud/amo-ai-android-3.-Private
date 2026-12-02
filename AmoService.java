package com.amoai.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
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
    private static String openApp(Context app, String pkg, String name) {
        Intent launch = app.getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch == null) return name + " اس فون میں موجود نہیں";
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            app.startActivity(launch);
            return name + " کھول رہی ہوں";
        } catch (Exception e) {
            return name + " نہیں کھل سکی";
        }
    }

    private static String localCommand(Context app, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        if (text.contains("کس نے بنایا") || text.contains("کس نے تخلیق")) {
            return "مجھے امان اللہ ہالو نے بنایا ہے";
        }
        boolean open = text.contains("کھول") || lower.contains("open");
        if (open) {
            if (text.contains("واٹس") || lower.contains("whatsapp")) {
                return openApp(app, "com.whatsapp", "واٹس ایپ");
            }
            if (text.contains("فیس بک") || lower.contains("facebook")) {
                return openApp(app, "com.facebook.katana", "فیس بک");
            }
            if (text.contains("یوٹیوب") || lower.contains("youtube")) {
                return openApp(app, "com.google.android.youtube", "یوٹیوب");
            }
            if (text.contains("کروم") || lower.contains("chrome")) {
                return openApp(app, "com.android.chrome", "کروم");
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
        status("Always ON بند ہے");
        super.onDestroy();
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
