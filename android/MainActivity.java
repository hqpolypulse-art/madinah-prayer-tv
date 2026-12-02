package com.madinah.prayertv;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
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

import java.io.ByteArrayInputStream;
import java.util.Calendar;
import java.util.TimeZone;

/**
 * Dependency-free API 19 activity. Only the bundled document may own the bridge.
 * Its CSP must include frame-src 'none', object-src 'none', and HTTPS-only
 * connect/media sources: universal file access is enabled specifically for XHR.
 * Dimming permits the system screen timeout; it is not a physical power-off API.
 * Wake requests remain subject to the TV's firmware, lock screen and OS policy.
 */
public class MainActivity extends Activity {
    private static final String LOCAL_URL = "file:///android_asset/index.html";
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
    private boolean scheduleEnabled;
    private int startHour;
    private int endHour;
    private boolean sleeping;
    private boolean destroyed;
    private volatile boolean trustedPage;
    // Use monotonic time so a wall-clock correction cannot extend temporary wake.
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

        PowerManager powerManager = (PowerManager) getSystemService(POWER_SERVICE);
        if (powerManager != null) {
            sleepCpuLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "MadinahTV:ScheduleSleep");
            sleepCpuLock.setReferenceCounted(false);
            // Deprecated but available on API 19. This is a brief wake request,
            // never the CPU lock that is held during scheduled screen sleep.
            legacyScreenWakeLock = powerManager.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                            | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "MadinahTV:ScreenWake");
            legacyScreenWakeLock.setReferenceCounted(false);
        }

        hideSystemUI();
        webView = new WebView(this);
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
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        }
        webView.setWebChromeClient(new WebChromeClient());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            webView.setWebViewClient(new ModernRestrictedWebViewClient());
        } else {
            webView.setWebViewClient(new RestrictedWebViewClient());
        }
        webView.addJavascriptInterface(bridge, BRIDGE_NAME);
        // No remote fallback: this page and its CSP are part of the signed APK.
        webView.loadUrl(LOCAL_URL);
        applyAwake(true);
        handler.post(scheduleCheck);
    }

    private class RestrictedWebViewClient extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, String url) {
            // Never launch a browser or load an external page with a bridge.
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
        public WebResourceResponse shouldInterceptRequest(WebView view, String url) {
            return filterResource(url);
        }

        @Override
        public void onReceivedSslError(WebView view, SslErrorHandler sslHandler, SslError error) {
            sslHandler.cancel();
        }
    }

    // Do not load API-21 WebResourceRequest callback types on KitKat.
    private final class ModernRestrictedWebViewClient extends RestrictedWebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            // Also reject external frame navigations where the callback fires.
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

    private static boolean isTrustedDocument(String url) {
        if (url == null) {
            return false;
        }
        // Permit only same-document fragments, not queries, sibling files or hosts.
        return LOCAL_URL.equals(url) || url.startsWith(LOCAL_URL + "#");
    }

    private static WebResourceResponse filterResource(String url) {
        if (isTrustedDocument(url)) {
            return null;
        }
        if (url != null && "https".equalsIgnoreCase(Uri.parse(url).getScheme())) {
            // HTTPS XHR/media only; bundled CSP forbids all remote frames/scripts.
            return null;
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
        // Bad pre-2025 clocks, disabled schedules and equal endpoints fail open.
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
        // A native Handler, not a suspended WebView timer, owns rechecks.
        // Every renewal has a two-minute timeout; no unbounded acquisition.
        if (sleepCpuLock != null) {
            try {
                sleepCpuLock.acquire(SLEEP_LOCK_TIMEOUT_MS);
            } catch (SecurityException ignored) {
                // Restricted firmware may refuse wake locks; scheduling is best effort.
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
            // Also request wake on an already-running activity, where the window
            // flag/setTurnScreenOn alone may not cause a new visibility transition.
            if (legacyScreenWakeLock != null) {
                try {
                    legacyScreenWakeLock.acquire(LEGACY_WAKE_TIMEOUT_MS);
                    handler.removeCallbacks(releaseLegacyWake);
                    handler.postDelayed(releaseLegacyWake, LEGACY_WAKE_TIMEOUT_MS);
                } catch (SecurityException ignored) {
                    // Neither this nor setTurnScreenOn guarantees physical TV wake.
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
                // A timed acquisition may expire between isHeld() and release().
            }
        }
    }

    public final class AndroidBridge {
        @JavascriptInterface
        public void sleepScreen() {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (!destroyed && trustedPage) {
                        // Ignore stale JS sleep requests during a manual wake or
                        // a fail-open/active schedule; native settings own sleep.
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

        /** Start/end are Madinah hours, 0..23; equal endpoints mean 24 hours. */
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
                    // Crucially, identical repeated calls do not reset the override.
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
        }
        recheckSchedule();
        hideSystemUI();
    }

    // Deliberately do not pause WebView timers/media on screen sleep or onPause.
    // This activity is not a foreground service; OS background/Doze policy applies.
    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideSystemUI();
        }
    }

    @Override
    public void onBackPressed() {
        // Keep the dedicated TV screen in its bundled single-page application.
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        trustedPage = false;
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
