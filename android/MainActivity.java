package com.madinah.prayertv;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URL;
import java.net.UnknownHostException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Locale;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

public class MainActivity extends Activity {
    private static final String REMOTE_URL = "https://madinah-prayer-tv.pages.dev/index.html";
    private static final int PREPARE_TIMEOUT_MS = 20000;
    private static final long SYNC_INTERVAL_MS = 15L * 60L * 1000L;

    private WebView webView;
    private MediaPlayer mediaPlayer;
    private PowerManager.WakeLock wakeLock;
    private SSLSocketFactory legacySslFactory;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable prepareWatchdog;
    private volatile int audioGeneration = 0;
    private File currentLocalFile = null;      // الملف المؤقت المنزَّل (وضع التشغيل المحلي)
    private boolean currentIsCached = false;   // هل التشغيل الحالي من ملف منزَّل؟

    private String currentAudioUrl = "";
    private int savedPositionMs = 0;
    private boolean isSleeping = false;
    private boolean wasPlayingBeforeBackground = false;
    private boolean loopAudio = false;
    private volatile boolean jsBusy = false;
    private volatile boolean pendingReload = false;
    private volatile boolean syncing = false;

    private final Runnable periodicSync = new Runnable() {
        @Override
        public void run() {
            syncRemotePageInBackground();
            applyPendingReload();
            handler.postDelayed(this, SYNC_INTERVAL_MS);
        }
    };

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            WindowManager.LayoutParams.FLAG_FULLSCREEN | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        );

        enableLegacySSL();
        cleanAudioCache();   // حذف أي ملفات صوت مؤقتة بقيت من تشغيل سابق

        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MadinahTV:AudioLock");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        } catch (Exception ignored) {
            // يتطلب صلاحية WAKE_LOCK في AndroidManifest.xml
        }

        webView = new WebView(this);
        setContentView(webView);
        hideSystemUI();

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
            settings.setAllowUniversalAccessFromFileURLs(true);
            settings.setAllowFileAccessFromFileURLs(true);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            settings.setMediaPlaybackRequiresUserGesture(false);
        }

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");
        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                jsBusy = false; // صفحة جديدة = حالة JS جديدة
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                hideSystemUI();
            }

            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                // شهادات Android 4.4 القديمة (ISRG/Let's Encrypt/Cloudflare) غير موثوقة في النظام
                handler.proceed();
            }
        });

        loadLocalOrCachedPage();
        syncRemotePageInBackground();
        handler.postDelayed(periodicSync, SYNC_INTERVAL_MS);
    }

    /**
     * لا نوقف الصوت في onPause: نافذة مؤقت النوم أو أي نافذة نظام فوق التطبيق
     * تسبب onPause فقط، وإيقاف الصوت عندها يقطع التسلسل ثم يعيده من البداية.
     * نوقفه فقط عندما يختفي التطبيق فعلاً (onStop) ونحفظ الموضع.
     */
    @Override
    protected void onStop() {
        super.onStop();
        if (!currentAudioUrl.isEmpty() && mediaPlayer != null) {
            wasPlayingBeforeBackground = true;
            try { savedPositionMs = mediaPlayer.getCurrentPosition(); } catch (Exception e) { savedPositionMs = 0; }
            audioGeneration++;
            cancelWatchdog();
            releasePlayer();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemUI();
        if (wasPlayingBeforeBackground && !currentAudioUrl.isEmpty() && !isSleeping) {
            wasPlayingBeforeBackground = false;
            if (currentIsCached) startCachedAudio(currentAudioUrl, savedPositionMs, true);
            else startNativeAudio(currentAudioUrl, false, savedPositionMs);
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(periodicSync);
        cancelWatchdog();
        audioGeneration++;
        releasePlayer();
        deleteLocalFile();
        cleanAudioCache();
        if (wakeLock != null && wakeLock.isHeld()) {
            try { wakeLock.release(); } catch (Exception ignored) {}
        }
        super.onDestroy();
    }

    // ------------------------------------------------------------------
    // SSL / TLS لـ Android 4.4
    // ------------------------------------------------------------------

    /** يفعّل TLS 1.1/1.2 (معطلة افتراضياً على API 19) ويتجاوز فحص الشهادات. */
    private static class LegacyTlsSocketFactory extends SSLSocketFactory {
        private final SSLSocketFactory delegate;

        LegacyTlsSocketFactory(SSLSocketFactory delegate) { this.delegate = delegate; }

        @Override public String[] getDefaultCipherSuites() { return delegate.getDefaultCipherSuites(); }
        @Override public String[] getSupportedCipherSuites() { return delegate.getSupportedCipherSuites(); }

        @Override
        public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
            return enable(delegate.createSocket(s, host, port, autoClose));
        }
        @Override
        public Socket createSocket(String host, int port) throws IOException, UnknownHostException {
            return enable(delegate.createSocket(host, port));
        }
        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException, UnknownHostException {
            return enable(delegate.createSocket(host, port, localHost, localPort));
        }
        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return enable(delegate.createSocket(host, port));
        }
        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
            return enable(delegate.createSocket(address, port, localAddress, localPort));
        }

        private Socket enable(Socket s) {
            if (s instanceof SSLSocket) {
                SSLSocket ssl = (SSLSocket) s;
                try {
                    ssl.setEnabledProtocols(new String[]{"TLSv1.2", "TLSv1.1", "TLSv1"});
                } catch (Exception e) {
                    try { ssl.setEnabledProtocols(new String[]{"TLSv1.1", "TLSv1"}); } catch (Exception ignored) {}
                }
            }
            return s;
        }
    }

    private void enableLegacySSL() {
        try {
            TrustManager[] trustAllCerts = new TrustManager[]{
                new X509TrustManager() {
                    public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                    public void checkClientTrusted(X509Certificate[] certs, String authType) {}
                    public void checkServerTrusted(X509Certificate[] certs, String authType) {}
                }
            };
            SSLContext sc;
            try {
                sc = SSLContext.getInstance("TLSv1.2");
            } catch (Exception e) {
                sc = SSLContext.getInstance("TLS");
            }
            sc.init(null, trustAllCerts, new SecureRandom());
            legacySslFactory = new LegacyTlsSocketFactory(sc.getSocketFactory());
            HttpsURLConnection.setDefaultSSLSocketFactory(legacySslFactory);
            HttpsURLConnection.setDefaultHostnameVerifier(new HostnameVerifier() {
                public boolean verify(String hostname, SSLSession session) { return true; }
            });
        } catch (Exception ignored) {}
    }

    // ------------------------------------------------------------------
    // الكاش وتحديث index.html
    // ------------------------------------------------------------------

    private File getCachedHtmlFile() {
        return new File(getFilesDir(), "cached_index.html");
    }

    private void loadLocalOrCachedPage() {
        File cached = getCachedHtmlFile();
        if (cached.exists() && cached.length() > 1000) {
            webView.loadUrl("file://" + cached.getAbsolutePath());
        } else {
            webView.loadUrl("file:///android_asset/index.html");
        }
    }

    private void syncRemotePageInBackground() {
        if (syncing) return;
        syncing = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String remoteHtml = downloadText(REMOTE_URL + "?t=" + System.currentTimeMillis());
                    if (remoteHtml == null || remoteHtml.length() < 1000) return;
                    // فحص غير حساس لحالة الأحرف (<!doctype html> أو <!DOCTYPE html>)
                    if (!remoteHtml.toLowerCase(Locale.US).contains("<!doctype html")) return;
                    if (!remoteHtml.contains("prayers-grid")) return;

                    File cached = getCachedHtmlFile();
                    String existing = "";
                    if (cached.exists()) existing = readFileText(cached);
                    if (remoteHtml.equals(existing)) return;

                    // كتابة إلى ملف مؤقت ثم إعادة تسمية: لا يتلف الكاش إذا انقطع التيار
                    File tmp = new File(getFilesDir(), "cached_index.html.tmp");
                    FileOutputStream fos = new FileOutputStream(tmp);
                    try {
                        fos.write(remoteHtml.getBytes("UTF-8"));
                        fos.flush();
                    } finally {
                        fos.close();
                    }
                    if (!tmp.renameTo(cached)) {
                        cached.delete();
                        if (!tmp.renameTo(cached)) return;
                    }
                    pendingReload = true;
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() { applyPendingReload(); }
                    });
                } catch (Exception ignored) {
                } finally {
                    syncing = false;
                }
            }
        }).start();
    }

    /** لا نعيد تحميل الصفحة أثناء تشغيل التسلسل الصوتي حتى لا نقطعه. */
    private boolean isPlaybackBusy() {
        return jsBusy || !currentAudioUrl.isEmpty();
    }

    private void applyPendingReload() {
        if (!pendingReload || webView == null) return;
        if (isPlaybackBusy()) return;
        pendingReload = false;
        webView.loadUrl("file://" + getCachedHtmlFile().getAbsolutePath());
    }

    private String readFileText(File file) {
        try {
            FileInputStream fis = new FileInputStream(file);
            try {
                return readAll(fis);
            } finally {
                fis.close();
            }
        } catch (Exception e) {
            return "";
        }
    }

    private String readAll(InputStream is) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
        return new String(bos.toByteArray(), "UTF-8");
    }

    /** تحميل نص مع اتباع التحويلات يدوياً (HttpURLConnection لا يتبع http→https تلقائياً). */
    private String downloadText(String urlString) {
        String current = urlString;
        for (int i = 0; i < 6; i++) {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(current);
                conn = (HttpURLConnection) url.openConnection();
                if (conn instanceof HttpsURLConnection && legacySslFactory != null) {
                    ((HttpsURLConnection) conn).setSSLSocketFactory(legacySslFactory);
                }
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(15000);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 4.4.2) MadinahTV/2.7");
                conn.setRequestProperty("Cache-Control", "no-cache");

                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.length() == 0) return null;
                    current = new URL(url, loc).toString(); // يدعم الروابط النسبية
                    continue;
                }
                if (code != 200) return null;
                InputStream is = conn.getInputStream();
                try {
                    return readAll(is);
                } finally {
                    is.close();
                }
            } catch (Exception e) {
                return null;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // الواجهة وإدارة الشاشة
    // ------------------------------------------------------------------

    private void hideSystemUI() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            );
        }
    }

    private void setKeepAwake(boolean on) {
        if (on) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            try {
                if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
            } catch (Exception ignored) {}
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            try {
                if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
            } catch (Exception ignored) {}
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (isSleeping && (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_SPACE)) {
            webView.post(new Runnable() {
                @Override
                public void run() {
                    webView.loadUrl("javascript:if(window.wakeFromOverlay){window.wakeFromOverlay();}");
                }
            });
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private void closeEntireApp() {
        wasPlayingBeforeBackground = false;
        jsBusy = false;
        stopNativeAudio(false);
        setKeepAwake(false); // FLAG_KEEP_SCREEN_ON + WakeLock
        handler.removeCallbacks(periodicSync);

        try {
            Intent homeIntent = new Intent(Intent.ACTION_MAIN);
            homeIntent.addCategory(Intent.CATEGORY_HOME);
            homeIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(homeIntent);
        } catch (Exception ignored) {}

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            finishAndRemoveTask();
        } else {
            finish();
        }
    }

    // ------------------------------------------------------------------
    // الصوت الأصلي (MediaPlayer)
    // ------------------------------------------------------------------

    private void notifyAudioState(final String state) {
        notifyAudioState(state, "");
    }

    /** يُرسل الحالة (والتفصيل اختيارياً) إلى JavaScript: onNativeAudioState(state, detail). */
    private void notifyAudioState(final String state, final String detail) {
        if (webView != null) {
            final String d = jsSafe(detail);
            webView.post(new Runnable() {
                @Override
                public void run() {
                    webView.loadUrl("javascript:if(window.onNativeAudioState){window.onNativeAudioState('" + state + "','" + d + "');}");
                }
            });
        }
    }

    /** نص آمن داخل رابط javascript: (حروف ASCII وأرقام ورموز بسيطة فقط، بحد أقصى 140 حرفاً). */
    private static String jsSafe(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length() && b.length() < 140; i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == ' ' || c == '.' || c == '_' || c == ':' || c == '/' || c == '(' || c == ')'
                    || c == ',' || c == '-' || c == '=';
            b.append(ok ? c : '_');
        }
        return b.toString();
    }

    private void cancelWatchdog() {
        if (prepareWatchdog != null) {
            handler.removeCallbacks(prepareWatchdog);
            prepareWatchdog = null;
        }
    }

    /** تحرير المشغل بصمت (بدون إشعار JS). */
    private void releasePlayer() {
        if (mediaPlayer != null) {
            try { mediaPlayer.setOnPreparedListener(null); } catch (Exception ignored) {}
            try { mediaPlayer.setOnCompletionListener(null); } catch (Exception ignored) {}
            try { mediaPlayer.setOnErrorListener(null); } catch (Exception ignored) {}
            try { mediaPlayer.stop(); } catch (Exception ignored) {}
            try { mediaPlayer.release(); } catch (Exception ignored) {}
            mediaPlayer = null;
        }
    }

    private void handleNativeFailure(String url, boolean triedHttp, int startMs) {
        audioGeneration++; // إبطال أي callbacks قديمة
        cancelWatchdog();
        releasePlayer();
        if (!triedHttp && url.startsWith("https://")) {
            startNativeAudio(url.replace("https://", "http://"), true, startMs);
        } else {
            currentAudioUrl = ""; // حتى لا يعيد onResume تشغيله بعد انتقال JS إلى <audio>
            notifyAudioState("error");
        }
    }

    private void startNativeAudio(final String url, final boolean triedHttp, final int startMs) {
        currentAudioUrl = url;
        currentIsCached = false;
        deleteLocalFile();
        final int gen = ++audioGeneration;
        cancelWatchdog();
        releasePlayer();
        notifyAudioState("loading");
        try {
            final boolean[] prepared = new boolean[]{false};
            MediaPlayer mp = new MediaPlayer();
            mediaPlayer = mp;
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mp.setLooping(loopAudio);
            mp.setDataSource(url);
            mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer p) {
                    if (gen != audioGeneration) return;
                    prepared[0] = true;
                    cancelWatchdog();
                    p.setLooping(loopAudio);
                    if (startMs > 0) {
                        try { p.seekTo(startMs); } catch (Exception ignored) {}
                    }
                    p.start();
                    notifyAudioState("playing");
                }
            });
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer p) {
                    if (gen != audioGeneration) return;
                    if (!loopAudio) {
                        currentAudioUrl = "";
                        notifyAudioState("ended");
                    }
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer p, int what, int extra) {
                    if (gen != audioGeneration) return true;
                    if (prepared[0]) {
                        // خطأ أثناء التشغيل: لا نعيد المحاولة بـ http، نسلّم لـ <audio> مباشرة
                        audioGeneration++;
                        cancelWatchdog();
                        releasePlayer();
                        currentAudioUrl = "";
                        notifyAudioState("error");
                    } else {
                        handleNativeFailure(url, triedHttp, startMs);
                    }
                    return true;
                }
            });
            // مؤقت حماية: على 4.4 قد يتعلق prepareAsync بلا خطأ عند فشل TLS
            prepareWatchdog = new Runnable() {
                @Override
                public void run() {
                    if (gen != audioGeneration) return;
                    handleNativeFailure(url, triedHttp, startMs);
                }
            };
            handler.postDelayed(prepareWatchdog, PREPARE_TIMEOUT_MS);
            mp.prepareAsync();
        } catch (Exception e) {
            handleNativeFailure(url, triedHttp, startMs);
        }
    }

    private void stopNativeAudio(boolean notify) {
        audioGeneration++;
        cancelWatchdog();
        releasePlayer();
        deleteLocalFile();
        currentIsCached = false;
        currentAudioUrl = "";
        if (notify) notifyAudioState("stopped");
    }

    // ------------------------------------------------------------------
    // التشغيل من ملف منزَّل مؤقتاً (الحل الجذري لـ Android 4.4)
    // يُنزَّل الملف عبر HttpURLConnection (TLS 1.2 مفعّل يدوياً) ثم يُشغَّل محلياً
    // ويُحذف فور انتهائه أو إيقافه، فلا يتدخل MediaPlayer في الشبكة إطلاقاً.
    // ------------------------------------------------------------------

    private File getAudioCacheDir() {
        File d = new File(getCacheDir(), "ruqyah");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private void deleteLocalFile() {
        if (currentLocalFile != null) {
            try { currentLocalFile.delete(); } catch (Exception ignored) {}
            currentLocalFile = null;
        }
    }

    private void cleanAudioCache() {
        try {
            File[] files = getAudioCacheDir().listFiles();
            if (files != null) {
                for (File f : files) {
                    try { f.delete(); } catch (Exception ignored) {}
                }
            }
        } catch (Exception ignored) {}
    }

    private void failCached(int gen, String reason) {
        if (gen != audioGeneration) return;
        audioGeneration++;
        cancelWatchdog();
        releasePlayer();
        deleteLocalFile();
        currentIsCached = false;
        currentAudioUrl = "";
        notifyAudioState("error", reason);
    }

    private void startCachedAudio(final String url, final int startMs, final boolean reuse) {
        currentAudioUrl = url;
        currentIsCached = true;
        final int gen = ++audioGeneration;
        cancelWatchdog();
        releasePlayer();
        notifyAudioState("loading");

        // استئناف بعد الرجوع من الخلفية: الملف ما زال موجوداً فلا نعيد تنزيله
        if (reuse && currentLocalFile != null && currentLocalFile.exists()
                && currentLocalFile.length() >= AudioDownloader.MIN_BYTES) {
            playLocalFile(currentLocalFile, gen, startMs);
            return;
        }

        deleteLocalFile();
        final File target = new File(getAudioCacheDir(), "part_" + gen + ".mp3");
        currentLocalFile = target;
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String err = AudioDownloader.download(url, target, legacySslFactory, new AudioDownloader.Listener() {
                    @Override
                    public boolean isCancelled() { return gen != audioGeneration; }
                    @Override
                    public void onProgress(int percent) {
                        if (gen == audioGeneration) notifyAudioState("downloading", String.valueOf(percent));
                    }
                });
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != audioGeneration) {   // أُلغي التشغيل أثناء التنزيل
                            try { target.delete(); } catch (Exception ignored) {}
                            return;
                        }
                        if (err != null) {
                            try { target.delete(); } catch (Exception ignored) {}
                            failCached(gen, "download: " + err);
                            return;
                        }
                        playLocalFile(target, gen, startMs);
                    }
                });
            }
        }, "audio-download").start();
    }

    private void playLocalFile(final File file, final int gen, final int startMs) {
        try {
            final boolean[] prepared = new boolean[]{false};
            MediaPlayer mp = new MediaPlayer();
            mediaPlayer = mp;
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mp.setLooping(false);
            FileInputStream fis = new FileInputStream(file);
            try {
                mp.setDataSource(fis.getFD());
            } finally {
                fis.close();   // آمن: MediaPlayer ينسخ المقبض
            }
            mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer p) {
                    if (gen != audioGeneration) return;
                    prepared[0] = true;
                    cancelWatchdog();
                    if (startMs > 0) {
                        try { p.seekTo(startMs); } catch (Exception ignored) {}
                    }
                    p.start();
                    notifyAudioState("playing");
                }
            });
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer p) {
                    if (gen != audioGeneration) return;
                    currentAudioUrl = "";
                    currentIsCached = false;
                    deleteLocalFile();   // حذف الملف فور انتهاء التشغيل
                    final MediaPlayer done = p;
                    handler.post(new Runnable() {   // تحرير المشغل ليُستعاد حيز الملف المحذوف
                        @Override
                        public void run() {
                            if (mediaPlayer == done) mediaPlayer = null;
                            try { done.release(); } catch (Exception ignored) {}
                        }
                    });
                    notifyAudioState("ended");
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer p, int what, int extra) {
                    if (gen != audioGeneration) return true;
                    failCached(gen, (prepared[0] ? "play" : "prepare") + " error what=" + what + " extra=" + extra);
                    return true;
                }
            });
            prepareWatchdog = new Runnable() {
                @Override
                public void run() {
                    if (gen != audioGeneration) return;
                    failCached(gen, "prepare timeout");
                }
            };
            handler.postDelayed(prepareWatchdog, PREPARE_TIMEOUT_MS);
            mp.prepareAsync();
        } catch (Exception e) {
            failCached(gen, "open failed: " + e.getClass().getSimpleName());
        }
    }

    /** تنزيل ملف إلى القرص. لا يعتمد على أي كلاس من Android حتى يمكن اختباره منفصلاً. */
    static final class AudioDownloader {
        interface Listener {
            boolean isCancelled();
            void onProgress(int percent);
        }

        static final long MIN_BYTES = 200L * 1024L;            // أصغر من هذا = ليس ملف صوت حقيقياً
        static final long MAX_BYTES = 200L * 1024L * 1024L;    // حد أمان

        /** يعيد null عند النجاح، أو نصاً قصيراً (ASCII) يشرح سبب الفشل. */
        static String download(String urlString, File target, SSLSocketFactory sslFactory, Listener listener) {
            String current = urlString;
            for (int hop = 0; hop < 6; hop++) {
                HttpURLConnection conn = null;
                try {
                    URL url = new URL(current);
                    conn = (HttpURLConnection) url.openConnection();
                    if (conn instanceof HttpsURLConnection && sslFactory != null) {
                        ((HttpsURLConnection) conn).setSSLSocketFactory(sslFactory);
                    }
                    conn.setRequestMethod("GET");
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(30000);
                    conn.setInstanceFollowRedirects(false);
                    conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 4.4.2) MadinahTV/2.8");
                    conn.setRequestProperty("Accept-Encoding", "identity");   // حتى يطابق Content-Length البايتات

                    int code = conn.getResponseCode();
                    if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                        String loc = conn.getHeaderField("Location");
                        if (loc == null || loc.length() == 0) return "redirect without Location";
                        current = new URL(url, loc).toString();
                        continue;
                    }
                    if (code != 200) return "HTTP " + code;

                    String type = conn.getContentType();
                    if (type != null && type.toLowerCase(Locale.US).startsWith("text/html")) {
                        return "not audio (" + type + ")";
                    }
                    long total = conn.getContentLength();   // -1 إذا غير معروف
                    if (total > MAX_BYTES) return "file too large";
                    File dir = target.getParentFile();
                    if (total > 0 && dir != null && dir.getUsableSpace() < total + 5L * 1024L * 1024L) {
                        return "not enough free space (" + (total / 1048576L) + " MB needed)";
                    }

                    InputStream in = conn.getInputStream();
                    FileOutputStream out = null;
                    try {
                        out = new FileOutputStream(target);
                        byte[] buf = new byte[16384];
                        long written = 0;
                        int lastPct = -1;
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            if (listener.isCancelled()) return "cancelled";
                            out.write(buf, 0, n);
                            written += n;
                            if (written > MAX_BYTES) return "file too large";
                            if (total > 0) {
                                int pct = (int) (written * 100L / total);
                                if (pct != lastPct && pct % 5 == 0) {
                                    lastPct = pct;
                                    listener.onProgress(pct);
                                }
                            }
                        }
                        out.flush();
                        if (total > 0 && written != total) return "incomplete " + written + "/" + total;
                        if (written < MIN_BYTES) return "too small (" + written + " bytes)";
                        return null;
                    } finally {
                        try { in.close(); } catch (Exception ignored) {}
                        if (out != null) { try { out.close(); } catch (Exception ignored) {} }
                    }
                } catch (Exception e) {
                    String m = e.getMessage();
                    return e.getClass().getSimpleName() + (m != null ? ": " + m : "");
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
            return "too many redirects";
        }
    }

    // ------------------------------------------------------------------
    // الجسر بين JavaScript وJava
    // ------------------------------------------------------------------

    public class AndroidBridge {
        @JavascriptInterface
        public void playAudio(final String url) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    wasPlayingBeforeBackground = false;
                    savedPositionMs = 0;
                    startNativeAudio(url, false, 0);
                }
            });
        }

        /** جديد (v28): تنزيل الملف مؤقتاً ثم تشغيله محلياً وحذفه بعد الانتهاء. */
        @JavascriptInterface
        public void playCachedAudio(final String url) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    wasPlayingBeforeBackground = false;
                    savedPositionMs = 0;
                    startCachedAudio(url, 0, false);
                }
            });
        }

        @JavascriptInterface
        public void stopAudio() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    wasPlayingBeforeBackground = false;
                    stopNativeAudio(true);
                }
            });
        }

        @JavascriptInterface
        public void setLoopMode(final boolean loop) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    loopAudio = loop;
                    if (mediaPlayer != null) {
                        try { mediaPlayer.setLooping(loop); } catch (Exception ignored) {}
                    }
                }
            });
        }

        @JavascriptInterface
        public void closeApp() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() { closeEntireApp(); }
            });
        }

        /** جديد: تفعيل/تحرير قفل الشاشة بدون إغلاق التطبيق. */
        @JavascriptInterface
        public void keepAwake(final boolean on) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() { setKeepAwake(on); }
            });
        }

        /** جديد: تخبر الجافا أن JS يشغّل التسلسل الصوتي، فلا يُعاد تحميل الصفحة وقتها. */
        @JavascriptInterface
        public void setBusy(final boolean busy) {
            jsBusy = busy;
            if (!busy) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() { applyPendingReload(); }
                });
            }
        }

        @JavascriptInterface
        public int getBridgeVersion() { return 28; }

        @JavascriptInterface
        public String fetchText(String url) {
            String res = downloadText(url);
            return res != null ? res : "";
        }

        @JavascriptInterface
        public void setSchedule(boolean enabled, int startHour, int endHour) {}

        @JavascriptInterface
        public void sleepScreen() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    isSleeping = true;
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    WindowManager.LayoutParams params = getWindow().getAttributes();
                    params.screenBrightness = 0.0f;
                    getWindow().setAttributes(params);
                }
            });
        }

        @JavascriptInterface
        public void wakeScreen() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    isSleeping = false;
                    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    WindowManager.LayoutParams params = getWindow().getAttributes();
                    params.screenBrightness = -1.0f;
                    getWindow().setAttributes(params);
                    hideSystemUI();
                }
            });
        }
    }
}