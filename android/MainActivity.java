package com.madinah.prayertv;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.media.AudioManager;
import android.media.MediaPlayer;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

public class MainActivity extends Activity {
    private static final String REMOTE_URL = "https://madinah-prayer-tv.pages.dev/index.html";
    private WebView webView;
    private MediaPlayer mediaPlayer;
    private PowerManager.WakeLock wakeLock;
    private String currentAudioUrl = "";
    private boolean isSleeping = false;
    private boolean wasPlayingBeforeBackground = false;
    private boolean loopAudio = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            WindowManager.LayoutParams.FLAG_FULLSCREEN | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        );

        enableLegacySSL();

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MadinahTV:AudioLock");
            wakeLock.acquire();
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
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                hideSystemUI();
            }
        });

        loadLocalOrCachedPage();
        syncRemotePageInBackground();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (mediaPlayer != null) {
            try {
                wasPlayingBeforeBackground = mediaPlayer.isPlaying();
            } catch (Exception e) {
                wasPlayingBeforeBackground = !currentAudioUrl.isEmpty();
            }
            stopNativeAudio();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemUI();
        if (wasPlayingBeforeBackground && !currentAudioUrl.isEmpty() && !isSleeping) {
            wasPlayingBeforeBackground = false;
            startNativeAudio(currentAudioUrl, false);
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
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, trustAllCerts, new SecureRandom());
            HttpsURLConnection.setDefaultSSLSocketFactory(sc.getSocketFactory());
            HttpsURLConnection.setDefaultHostnameVerifier(new HostnameVerifier() {
                public boolean verify(String hostname, SSLSession session) { return true; }
            });
        } catch (Exception ignored) {}
    }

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
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String remoteHtml = downloadText(REMOTE_URL + "?t=" + System.currentTimeMillis());
                    if (remoteHtml != null && remoteHtml.contains("<!DOCTYPE html>") && remoteHtml.contains("prayers-grid")) {
                        File cached = getCachedHtmlFile();
                        String existing = "";
                        if (cached.exists()) {
                            existing = readFileText(cached);
                        }
                        if (!remoteHtml.equals(existing)) {
                            FileOutputStream fos = new FileOutputStream(cached);
                            fos.write(remoteHtml.getBytes("UTF-8"));
                            fos.close();
                            runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    webView.loadUrl("file://" + getCachedHtmlFile().getAbsolutePath());
                                }
                            });
                        }
                    }
                } catch (Exception ignored) {}
            }
        }).start();
    }

    private String readFileText(File file) {
        try {
            FileInputStream fis = new FileInputStream(file);
            BufferedReader reader = new BufferedReader(new InputStreamReader(fis, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append("\n");
            }
            reader.close();
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private String downloadText(String urlString) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlString);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(15000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 4.4.2) MadinahTV/2.6");

            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM || code == HttpURLConnection.HTTP_MOVED_TEMP || code == 307 || code == 308) {
                String newUrl = conn.getHeaderField("Location");
                conn.disconnect();
                if (newUrl != null && !newUrl.isEmpty()) {
                    return downloadText(newUrl);
                }
            }
            if (code != 200) return null;

            InputStream is = conn.getInputStream();
            BufferedReader reader = new BufferedReader(new InputStreamReader(is, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append("\n");
            }
            reader.close();
            return sb.toString();
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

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

    private void notifyAudioState(final String state) {
        if (webView != null) {
            webView.post(new Runnable() {
                @Override
                public void run() {
                    webView.loadUrl("javascript:if(window.onNativeAudioState){window.onNativeAudioState('" + state + "');}");
                }
            });
        }
    }

    private void closeEntireApp() {
        wasPlayingBeforeBackground = false;
        currentAudioUrl = "";
        stopNativeAudio();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (wakeLock != null && wakeLock.isHeld()) {
            try { wakeLock.release(); } catch (Exception ignored) {}
        }
        // الانتقال أولاً إلى الشاشة الرئيسية (Home Launcher) بدلاً من الرجوع إلى مدخل HD1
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

    private void startNativeAudio(final String url, final boolean fallbackToHttp) {
        currentAudioUrl = url;
        notifyAudioState("loading");
        try {
            if (mediaPlayer != null) {
                try { mediaPlayer.stop(); } catch (Exception ignored) {}
                try { mediaPlayer.release(); } catch (Exception ignored) {}
                mediaPlayer = null;
            }
            mediaPlayer = new MediaPlayer();
            mediaPlayer.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mediaPlayer.setLooping(loopAudio);
            mediaPlayer.setDataSource(url);
            mediaPlayer.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer mp) {
                    mp.setLooping(loopAudio);
                    mp.start();
                    notifyAudioState("playing");
                }
            });
            mediaPlayer.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer mp) {
                    if (!loopAudio) {
                        notifyAudioState("ended");
                    }
                }
            });
            mediaPlayer.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer mp, int what, int extra) {
                    if (!fallbackToHttp && url.startsWith("https://")) {
                        startNativeAudio(url.replace("https://", "http://"), true);
                    } else {
                        notifyAudioState("error");
                    }
                    return true;
                }
            });
            mediaPlayer.prepareAsync();
        } catch (Exception e) {
            if (!fallbackToHttp && url.startsWith("https://")) {
                startNativeAudio(url.replace("https://", "http://"), true);
            } else {
                notifyAudioState("error");
            }
        }
    }

    private void stopNativeAudio() {
        try {
            if (mediaPlayer != null) {
                if (mediaPlayer.isPlaying()) mediaPlayer.stop();
                mediaPlayer.release();
                mediaPlayer = null;
            }
        } catch (Exception ignored) {}
        notifyAudioState("stopped");
    }

    public class AndroidBridge {
        @JavascriptInterface
        public void playAudio(final String url) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    startNativeAudio(url, false);
                }
            });
        }

        @JavascriptInterface
        public void stopAudio() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    wasPlayingBeforeBackground = false;
                    stopNativeAudio();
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
                public void run() {
                    closeEntireApp();
                }
            });
        }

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

    @Override
    protected void onDestroy() {
        stopNativeAudio();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }
}