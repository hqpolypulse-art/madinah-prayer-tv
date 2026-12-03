package com.madinah.prayertv;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Calendar;
import java.util.TimeZone;

public class MainActivity extends Activity {
    private static final String REMOTE_URL = "https://madinah-prayer-tv.pages.dev/index.html";
    private static final String ASSET_URL = "file:///android_asset/index.html";
    private static final String BRIDGE_NAME = "AndroidBridge";
    private static final String PREFS_NAME = "madinah_screen_schedule";
    private static final long RECHECK_MS = 15000L;
    private static final long SLEEP_LOCK_TIMEOUT_MS = 120000L;
    private static final long LEGACY_WAKE_TIMEOUT_MS = 3000L;
    private static final long TEMPORARY_WAKE_MS = 5L * 60L * 1000L;
    private static final TimeZone MADINAH_ZONE = TimeZone.getTimeZone("Asia/Riyadh");

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final AndroidBridge bridge = new AndroidBridge();
    private WebView webView;
    private SharedPreferences preferences;
    private PowerManager.WakeLock sleepCpuLock;
    private PowerManager.WakeLock legacyScreenWakeLock;
    private MediaPlayer nativePlayer;
    private String currentAudioUrl = "";
    private String cachedLocalUrl = ASSET_URL;
    private boolean nativeAudioRequested = false;
    private boolean nativeAudioPlaying = false;
    private boolean scheduleEnabled;
    private int startHour;
    private int endHour;
    private boolean sleeping;
    private boolean destroyed;
    private volatile boolean trustedPage;
    private long temporaryWakeUntil;
    private float originalBrightness;

    private final Runnable scheduleCheck = new Runnable() {
        @Override
        public void run() {
            if (destroyed) {
                return;
            }
            recheckSchedule();
            handler.postDelayed(this, RECHECK_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        originalBrightness = getWindow().getAttributes().screenBrightness;
        preferences = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        scheduleEnabled = preferences.getBoolean("enabled", false);
        startHour = preferences.getInt("start", 7);
        endHour = preferences.getInt("end", 21);
        if (!validHour(startHour) || !validHour(endHour)) {
            scheduleEnabled = false;
            startHour = 7;
            endHour = 21;
        }

        File cachedHtml = new File(getFilesDir(), "cached_index.html");
        if (cachedHtml.exists() && cachedHtml.length() > 1000) {
            cachedLocalUrl = Uri.fromFile(cachedHtml).toString();
        }

        PowerManager powerManager = (PowerManager) getSystemService(POWER_SERVICE);
        if (powerManager != null) {
            sleepCpuLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "MadinahTV:ScheduleSleep");
            sleepCpuLock.setReferenceCounted(false);
            legacyScreenWakeLock = powerManager.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                            | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "MadinahTV:ScreenWake");
            legacyScreenWakeLock.setReferenceCounted(false);
        }

        hideSystemUI();
        webView = new WebView(this);
        webView.setFocusable(true);
        webView.setFocusableInTouchMode(true);
        webView.requestFocus();
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(false);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }
        webView.setWebChromeClient(new WebChromeClient());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            webView.setWebViewClient(new ModernRestrictedWebViewClient());
        } else {
            webView.setWebViewClient(new RestrictedWebViewClient());
        }
        webView.addJavascriptInterface(bridge, BRIDGE_NAME);
        webView.loadUrl(cachedLocalUrl);
        syncRemotePageInBackground(cachedHtml);
        applyAwake(true);
        handler.post(scheduleCheck);
    }

    private void syncRemotePageInBackground(final File targetFile) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                HttpURLConnection conn = null;
                try {
                    URL url = new URL(REMOTE_URL);
                    conn = (HttpURLConnection) url.openConnection();
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(15000);
                    conn.setRequestMethod("GET");
                    if (conn.getResponseCode() == 200) {
                        BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
                        StringBuilder sb = new StringBuilder();
                        String line;
                        while ((line = reader.readLine()) != null) {
                            sb.append(line).append('\n');
                        }
                        reader.close();
                        String newHtml = sb.toString();
                        if (newHtml.contains("MadinahTV") && newHtml.length() > 1000) {
                            String oldHtml = "";
                            if (targetFile.exists()) {
                                BufferedReader oldReader = new BufferedReader(new InputStreamReader(new java.io.FileInputStream(targetFile), "UTF-8"));
                                StringBuilder oldSb = new StringBuilder();
                                while ((line = oldReader.readLine()) != null) {
                                    oldSb.append(line).append('\n');
                                }
                                oldReader.close();
                                oldHtml = oldSb.toString();
                            }
                            if (!newHtml.equals(oldHtml)) {
                                FileOutputStream fos = new FileOutputStream(targetFile);
                                fos.write(newHtml.getBytes("UTF-8"));
                                fos.close();
                                cachedLocalUrl = Uri.fromFile(targetFile).toString();
                                handler.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (webView != null && !destroyed) {
                                            webView.loadUrl(cachedLocalUrl);
                                        }
                                    }
                                });
                            }
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (conn != null) {
                        conn.disconnect();
                    }
                }
            }
        }).start();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (webView != null) {
            webView.requestFocus();
        }
        return super.dispatchKeyEvent(event);
    }

    private void startNativeAudio(String url) {
        if (destroyed || url == null || url.isEmpty()) {
            return;
        }
        if (!url.startsWith("https://") && !url.startsWith("http://")) {
            return;
        }
        nativeAudioRequested = true;
        if (nativePlayer != null && url.equals(currentAudioUrl) && nativeAudioPlaying) {
            return;
        }
        stopNativeAudio(true);
        currentAudioUrl = url;
        try {
            nativePlayer = new MediaPlayer();
            nativePlayer.setAudioStreamType(AudioManager.STREAM_MUSIC);
            nativePlayer.setLooping(true);
            nativePlayer.setDataSource(url);
            nativePlayer.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer mp) {
                    if (destroyed || !nativeAudioRequested) {
                        stopNativeAudio(false);
                        return;
                    }
                    mp.start();
                    nativeAudioPlaying = true;
                    notifyJsAudioState("playing");
                }
            });
            nativePlayer.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer mp, int what, int extra) {
                    nativeAudioPlaying = false;
                    if (currentAudioUrl.startsWith("https://")) {
                        String httpUrl = "http://" + currentAudioUrl.substring(8);
                        startNativeAudio(httpUrl);
                    } else {
                        notifyJsAudioState("error");
                    }
                    return true;
                }
            });
            nativePlayer.prepareAsync();
            notifyJsAudioState("loading");
        } catch (Exception e) {
            nativeAudioPlaying = false;
            notifyJsAudioState("error");
        }
    }

    private void stopNativeAudio(boolean keepRequested) {
        if (!keepRequested) {
            nativeAudioRequested = false;
        }
        nativeAudioPlaying = false;
        if (nativePlayer != null) {
            try {
                if (nativePlayer.isPlaying()) {
                    nativePlayer.stop();
                }
            } catch (Exception ignored) {
            }
            try {
                nativePlayer.reset();
                nativePlayer.release();
            } catch (Exception ignored) {
            }
            nativePlayer = null;
        }
        if (!keepRequested) {
            notifyJsAudioState("stopped");
        }
    }

    private void notifyJsAudioState(final String state) {
        if (webView != null && !destroyed) {
            webView.post(new Runnable() {
                @Override
                public void run() {
                    if (webView != null && !destroyed) {
                        webView.loadUrl("javascript:if(window.onNativeAudioState)window.onNativeAudioState('" + state + "');");
                    }
                }
            });
        }
    }

    private class RestrictedWebViewClient extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, String url) {
            return !isTrustedDocument(url);
        }

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            trustedPage = isTrustedDocument(url);
            if (!trustedPage) {
                view.removeJavascriptInterface(BRIDGE_NAME);
                view.stopLoading();
            }
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            super.onPageFinished(view, url);
            view.requestFocus();
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, String url) {
            return filterResource(url);
        }

        @Override
        public void onReceivedSslError(WebView view, SslErrorHandler sslHandler, SslError error) {
            sslHandler.cancel();
        }
    }

    private final class ModernRestrictedWebViewClient extends RestrictedWebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            return !isTrustedDocument(request.getUrl().toString());
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            String url = request.getUrl().toString();
            if (request.isForMainFrame() && !isTrustedDocument(url)) {
                return blockedResource();
            }
            return filterResource(url);
        }
    }

    private boolean isTrustedDocument(String url) {
        if (url == null) {
            return false;
        }
        return ASSET_URL.equals(url) || url.startsWith(ASSET_URL + "#")
                || cachedLocalUrl.equals(url) || url.startsWith(cachedLocalUrl + "#");
    }

    private WebResourceResponse filterResource(String url) {
        if (isTrustedDocument(url)) {
            return null;
        }
        if (url != null) {
            String scheme = Uri.parse(url).getScheme();
            if ("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme)) {
                return null;
            }
        }
        return blockedResource();
    }

    private static WebResourceResponse blockedResource() {
        return new WebResourceResponse("text/plain", "UTF-8",
                new ByteArrayInputStream(new byte[0]));
    }

    private static boolean validHour(int hour) {
        return hour >= 0 && hour <= 23;
    }

    private boolean outsideSchedule() {
        Calendar now = Calendar.getInstance(MADINAH_ZONE);
        if (!scheduleEnabled || now.get(Calendar.YEAR) < 2025 || startHour == endHour) {
            return false;
        }
        int hour = now.get(Calendar.HOUR_OF_DAY);
        boolean inside = startHour < endHour
                ? hour >= startHour && hour < endHour
                : hour >= startHour || hour < endHour;
        return !inside;
    }

    private void recheckSchedule() {
        if (destroyed) {
            return;
        }
        boolean scheduledSleep = outsideSchedule();
        long now = SystemClock.elapsedRealtime();
        if (!scheduledSleep || now >= temporaryWakeUntil) {
            temporaryWakeUntil = 0L;
            handler.removeCallbacks(temporaryWakeExpiry);
        }
        if (scheduledSleep && temporaryWakeUntil == 0L) {
            applySleep();
        } else {
            applyAwake(sleeping);
        }
    }

    private void applySleep() {
        stopNativeAudio(false);
        if (sleepCpuLock != null) {
            try {
                sleepCpuLock.acquire(SLEEP_LOCK_TIMEOUT_MS);
            } catch (SecurityException ignored) {
            }
        }
        if (!sleeping) {
            releaseLock(legacyScreenWakeLock);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                setTurnScreenOn(false);
            }
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
            WindowManager.LayoutParams attributes = getWindow().getAttributes();
            attributes.screenBrightness = 0.0f;
            getWindow().setAttributes(attributes);
            sleeping = true;
        }
    }

    private void applyAwake(boolean requestPanelWake) {
        releaseLock(sleepCpuLock);
        sleeping = false;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams attributes = getWindow().getAttributes();
        attributes.screenBrightness = originalBrightness;
        getWindow().setAttributes(attributes);
        if (requestPanelWake) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                setTurnScreenOn(true);
            } else {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
            }
            if (legacyScreenWakeLock != null) {
                try {
                    legacyScreenWakeLock.acquire(LEGACY_WAKE_TIMEOUT_MS);
                    handler.removeCallbacks(releaseLegacyWake);
                    handler.postDelayed(releaseLegacyWake, LEGACY_WAKE_TIMEOUT_MS);
                } catch (SecurityException ignored) {
                }
            }
            hideSystemUI();
        }
    }

    private final Runnable releaseLegacyWake = new Runnable() {
        @Override
        public void run() {
            releaseLock(legacyScreenWakeLock);
        }
    };

    private final Runnable temporaryWakeExpiry = new Runnable() {
        @Override
        public void run() {
            recheckSchedule();
        }
    };

    private static void releaseLock(PowerManager.WakeLock lock) {
        if (lock != null && lock.isHeld()) {
            try {
                lock.release();
            } catch (RuntimeException ignored) {
            }
        }
    }

    public final class AndroidBridge {
        @JavascriptInterface
        public String fetchText(final String urlStr) {
            if (destroyed || !trustedPage || urlStr == null) {
                return "";
            }
            if (!urlStr.startsWith("https://api.aladhan.com/")
                    && !urlStr.startsWith("http://api.aladhan.com/")
                    && !urlStr.startsWith("https://api.open-meteo.com/")
                    && !urlStr.startsWith("http://api.open-meteo.com/")) {
                return "";
            }
            HttpURLConnection conn = null;
            try {
                URL url = new URL(urlStr);
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(15000);
                conn.setRequestMethod("GET");
                int code = conn.getResponseCode();
                if (code != 200) {
                    return "";
                }
                BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                }
                reader.close();
                return sb.toString();
            } catch (Exception e) {
                return "";
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }

        @JavascriptInterface
        public void playAudio(final String url) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (!destroyed && trustedPage && !outsideSchedule()) {
                        startNativeAudio(url);
                    }
                }
            });
        }

        @JavascriptInterface
        public void stopAudio() {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (!destroyed && trustedPage) {
                        stopNativeAudio(false);
                    }
                }
            });
        }

        @JavascriptInterface
        public boolean isAudioPlaying() {
            return nativeAudioPlaying;
        }

        @JavascriptInterface
        public void sleepScreen() {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (!destroyed && trustedPage) {
                        recheckSchedule();
                    }
                }
            });
        }

        @JavascriptInterface
        public void wakeScreen() {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (!destroyed && trustedPage) {
                        handler.removeCallbacks(temporaryWakeExpiry);
                        if (outsideSchedule()) {
                            temporaryWakeUntil = SystemClock.elapsedRealtime() + TEMPORARY_WAKE_MS;
                            handler.postDelayed(temporaryWakeExpiry, TEMPORARY_WAKE_MS);
                        } else {
                            temporaryWakeUntil = 0L;
                        }
                        applyAwake(true);
                    }
                }
            });
        }

        @JavascriptInterface
        public void setSchedule(final boolean enabled, final int start, final int end) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (destroyed || !trustedPage) {
                        return;
                    }
                    boolean valid = validHour(start) && validHour(end);
                    boolean nextEnabled = enabled && valid;
                    int nextStart = valid ? start : 7;
                    int nextEnd = valid ? end : 21;
                    boolean changed = scheduleEnabled != nextEnabled
                            || startHour != nextStart || endHour != nextEnd;
                    if (changed) {
                        scheduleEnabled = nextEnabled;
                        startHour = nextStart;
                        endHour = nextEnd;
                        temporaryWakeUntil = 0L;
                        handler.removeCallbacks(temporaryWakeExpiry);
                        preferences.edit().putBoolean("enabled", scheduleEnabled)
                                .putInt("start", startHour).putInt("end", endHour).apply();
                    }
                    recheckSchedule();
                }
            });
        }
    }

    private void hideSystemUI() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) {
            webView.onResume();
            webView.requestFocus();
        }
        recheckSchedule();
        hideSystemUI();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideSystemUI();
            if (webView != null) {
                webView.requestFocus();
            }
        }
    }

    @Override
    public void onBackPressed() {
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        trustedPage = false;
        stopNativeAudio(false);
        handler.removeCallbacksAndMessages(null);
        releaseLock(sleepCpuLock);
        releaseLock(legacyScreenWakeLock);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setTurnScreenOn(false);
        }
        WindowManager.LayoutParams attributes = getWindow().getAttributes();
        attributes.screenBrightness = originalBrightness;
        getWindow().setAttributes(attributes);
        if (webView != null) {
            webView.removeJavascriptInterface(BRIDGE_NAME);
            webView.stopLoading();
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
