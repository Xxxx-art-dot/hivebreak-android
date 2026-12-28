package com.hivebreak.game;

import android.app.Activity;
import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import com.startapp.sdk.adsbase.Ad;
import com.startapp.sdk.adsbase.StartAppAd;
import com.startapp.sdk.adsbase.StartAppSDK;
import com.startapp.sdk.adsbase.adlisteners.AdDisplayListener;
import com.startapp.sdk.adsbase.adlisteners.AdEventListener;
import com.startapp.sdk.adsbase.adlisteners.VideoListener;

import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Thread-safe, multi-Activity Start.io (formerly StartApp) SDK 5.2.6 bridge for Hivebreak.
 *
 * Verified against com.startapp:inapp-sdk:5.2.6 bytecode via javap:
 * - Splash Ads disabled via StartAppAd.disableSplash().
 * - Return Ads disabled via initParams(...).setReturnAdsEnabled(false) and enableReturnAds(false).
 * - Auto-interstitials disabled via StartAppAd.disableAutoInterstitial().
 * - No banner ads are shown so on-screen touch controls are never obscured.
 */
public final class AdBridge {
    private static final String TAG = "HivebreakAds";
    public static final String STARTIO_APP_ID = "211136792";
    private static final long INTERSTITIAL_COOLDOWN_MS = 180_000L; // 3 minutes

    /**
     * Optional UI callback for Java-initiated rewarded video requests (e.g., from LauncherActivity).
     * Callbacks are always delivered on the main (UI) thread.
     */
    public interface RewardCallback {
        void onRewarded();
        void onNotReady();
    }

    private static final Object LOCK = new Object();
    private static volatile WeakReference<Activity> sActivityRef = new WeakReference<>(null);
    private static volatile Context sAppContext = null;

    private static volatile StartAppAd sInterstitialAd = null;
    private static volatile StartAppAd sRewardedAd = null;

    private static final AtomicBoolean sSdkInitialized = new AtomicBoolean(false);
    private static final AtomicBoolean sNativeBound = new AtomicBoolean(false);
    private static final AtomicBoolean sInterstitialLoading = new AtomicBoolean(false);
    private static final AtomicBoolean sRewardedLoading = new AtomicBoolean(false);
    private static final AtomicBoolean sAdCurrentlyShowing = new AtomicBoolean(false);

    private static volatile boolean sHasShownInterstitial = false;
    private static volatile long sLastInterstitialShownMs = 0L;
    private static volatile boolean sRewardedFailedLast = false;

    private AdBridge() {
    }

    /**
     * Returns true when a rewarded video load request is actively in flight.
     * Used by UI callers to differentiate "still loading" from "no ad available".
     */
    public static boolean isRewardedLoading() {
        return sRewardedLoading.get();
    }

    /**
     * Returns true if the last rewarded video load attempt failed (e.g., no fill).
     */
    public static boolean didRewardedFailLast() {
        return sRewardedFailedLast;
    }

    private static native void nativeRegisterBridge();
    private static native void onRewardGranted();

    /**
     * Idempotently initialize Start.io SDK and update the active Activity reference.
     * Safe to call from both LauncherActivity.onCreate() and UnvanquishedActivity.onCreate():
     * re-entering never resets SDK state or discards already-ready preloaded ads.
     */
    public static void init(final Activity activity, final boolean isDebug) {
        if (activity == null) {
            return;
        }
        synchronized (LOCK) {
            sActivityRef = new WeakReference<>(activity);
            sAppContext = activity.getApplicationContext();
        }

        activity.runOnUiThread(() -> {
            if (isActivityGone(activity)) {
                return;
            }
            try {
                if (sSdkInitialized.compareAndSet(false, true)) {
                    StartAppSDK.setTestAdsEnabled(isDebug);
                    StartAppAd.disableSplash();
                    StartAppAd.disableAutoInterstitial();
                    StartAppSDK.enableReturnAds(false);
                    StartAppSDK.initParams(activity.getApplicationContext(), STARTIO_APP_ID)
                        .setReturnAdsEnabled(false)
                        .init();
                    Log.i(TAG, "Start.io SDK 5.2.6 initialized (testAds=" + isDebug + ")");
                }
                preloadInterstitialIfNeededOnUi(activity);
                preloadRewardedIfNeededOnUi(activity);
            } catch (Throwable t) {
                Log.w(TAG, "Start.io init failed safely: " + t.getMessage());
            }
        });
    }

    /**
     * Bind native JNI references in libmain.so.
     * MUST be called strictly AFTER System.loadLibrary("main") succeeds.
     */
    public static void bindNative() {
        if (sNativeBound.get()) {
            return;
        }
        try {
            nativeRegisterBridge();
            sNativeBound.set(true);
            Log.i(TAG, "AdBridge JNI native callbacks registered");
        } catch (UnsatisfiedLinkError e) {
            Log.e(TAG, "Failed to bind native AdBridge (libmain.so missing symbol?): " + e.getMessage());
        } catch (Throwable t) {
            Log.w(TAG, "Unexpected error binding native AdBridge: " + t.getMessage());
        }
    }

    /**
     * Safely release Activity references ONLY if the destroying Activity is still the active one.
     * Prevents LauncherActivity.onDestroy() from wiping out UnvanquishedActivity's active bridge.
     */
    public static void destroy(final Activity activity) {
        if (activity == null) {
            return;
        }
        boolean cleared = false;
        synchronized (LOCK) {
            Activity current = sActivityRef.get();
            if (current == null || current == activity) {
                sActivityRef.clear();
                sInterstitialAd = null;
                sRewardedAd = null;
                cleared = true;
            }
        }
        if (cleared) {
            sInterstitialLoading.set(false);
            sRewardedLoading.set(false);
            sAdCurrentlyShowing.set(false);
        }
    }

    /**
     * Set EU/EEA GDPR personalized ads consent ("pas" key verified in Start.io 5.2.6).
     */
    public static void setEuropeanConsent(final Activity activity, final boolean consented) {
        Context ctx = (activity != null) ? activity.getApplicationContext() : sAppContext;
        if (ctx == null) {
            return;
        }
        try {
            StartAppSDK.setUserConsent(ctx, "pas", System.currentTimeMillis(), consented);
            Log.i(TAG, "Updated Start.io GDPR/PAS consent: " + consented);
        } catch (Throwable t) {
            Log.w(TAG, "setEuropeanConsent failed: " + t.getMessage());
        }
    }

    /**
     * Invoked from native C++ (any thread) at safe non-gameplay transitions:
     * match end / intermission or disconnect back to main menu.
     * Enforces a strict 3-minute cooldown via SystemClock.elapsedRealtime().
     */
    public static void showInterstitialIfReady() {
        final Activity activity = getActiveActivity();
        if (activity == null) {
            return;
        }

        final long now = SystemClock.elapsedRealtime();
        if (sHasShownInterstitial && (now - sLastInterstitialShownMs) < INTERSTITIAL_COOLDOWN_MS) {
            return;
        }
        if (sAdCurrentlyShowing.get()) {
            return;
        }

        activity.runOnUiThread(() -> {
            if (isActivityGone(activity)) {
                return;
            }
            final long uiNow = SystemClock.elapsedRealtime();
            if (sHasShownInterstitial && (uiNow - sLastInterstitialShownMs) < INTERSTITIAL_COOLDOWN_MS) {
                return;
            }
            if (!sAdCurrentlyShowing.compareAndSet(false, true)) {
                return;
            }

            final StartAppAd ad;
            synchronized (LOCK) {
                ad = sInterstitialAd;
            }

            if (ad == null || !ad.isReady()) {
                sAdCurrentlyShowing.set(false);
                preloadInterstitialOnUi(activity);
                return;
            }

            try {
                boolean shown = ad.showAd(new AdDisplayListener() {
                    @Override
                    public void adHidden(Ad ignored) {
                        sAdCurrentlyShowing.set(false);
                        Activity a = getActiveActivity();
                        if (a != null) {
                            a.runOnUiThread(() -> preloadInterstitialOnUi(a));
                        }
                    }

                    @Override
                    public void adDisplayed(Ad ignored) {
                        sHasShownInterstitial = true;
                        sLastInterstitialShownMs = SystemClock.elapsedRealtime();
                    }

                    @Override
                    public void adClicked(Ad ignored) {
                    }

                    @Override
                    public void adNotDisplayed(Ad ignored) {
                        sAdCurrentlyShowing.set(false);
                        Activity a = getActiveActivity();
                        if (a != null) {
                            a.runOnUiThread(() -> preloadInterstitialOnUi(a));
                        }
                    }
                });
                if (!shown) {
                    sAdCurrentlyShowing.set(false);
                    preloadInterstitialOnUi(activity);
                }
            } catch (Throwable t) {
                sAdCurrentlyShowing.set(false);
                Log.w(TAG, "showInterstitialIfReady error: " + t.getMessage());
            }
        });
    }

    /**
     * Invoked from native C++ (JNI signature ()V) when the user requests a rewarded video.
     */
    public static void showRewardedVideo() {
        showRewardedVideo(null);
    }

    /**
     * Invoked from Java UI (e.g., LauncherActivity) or C++ when the user requests a rewarded video.
     * Safe to call before native libraries load; notifies both native onRewardGranted() (if bound)
     * and the optional UI RewardCallback on the main thread when the video completes.
     */
    public static void showRewardedVideo(final RewardCallback callback) {
        final Activity activity = getActiveActivity();
        if (activity == null) {
            return;
        }
        if (sAdCurrentlyShowing.get()) {
            return;
        }

        activity.runOnUiThread(() -> {
            if (isActivityGone(activity)) {
                return;
            }
            if (!sAdCurrentlyShowing.compareAndSet(false, true)) {
                return;
            }

            final StartAppAd ad;
            synchronized (LOCK) {
                ad = sRewardedAd;
            }

            if (ad == null || !ad.isReady()) {
                sAdCurrentlyShowing.set(false);
                preloadRewardedOnUi(activity);
                if (callback != null) {
                    callback.onNotReady();
                }
                return;
            }

            try {
                ad.setVideoListener(new VideoListener() {
                    @Override
                    public void onVideoCompleted() {
                        dispatchNativeRewardGranted();
                        if (callback != null) {
                            Activity a = getActiveActivity();
                            if (a != null) {
                                a.runOnUiThread(callback::onRewarded);
                            }
                        }
                    }
                });
                boolean shown = ad.showAd(new AdDisplayListener() {
                    @Override
                    public void adHidden(Ad ignored) {
                        sAdCurrentlyShowing.set(false);
                        Activity a = getActiveActivity();
                        if (a != null) {
                            a.runOnUiThread(() -> preloadRewardedOnUi(a));
                        }
                    }

                    @Override
                    public void adDisplayed(Ad ignored) {
                    }

                    @Override
                    public void adClicked(Ad ignored) {
                    }

                    @Override
                    public void adNotDisplayed(Ad ignored) {
                        sAdCurrentlyShowing.set(false);
                        Activity a = getActiveActivity();
                        if (a != null) {
                            a.runOnUiThread(() -> {
                                preloadRewardedOnUi(a);
                                if (callback != null) {
                                    callback.onNotReady();
                                }
                            });
                        }
                    }
                });
                if (!shown) {
                    sAdCurrentlyShowing.set(false);
                    preloadRewardedOnUi(activity);
                    if (callback != null) {
                        callback.onNotReady();
                    }
                }
            } catch (Throwable t) {
                sAdCurrentlyShowing.set(false);
                Log.w(TAG, "showRewardedVideo error: " + t.getMessage());
                if (callback != null) {
                    callback.onNotReady();
                }
            }
        });
    }

    private static void preloadInterstitialIfNeededOnUi(final Activity activity) {
        final StartAppAd existing;
        synchronized (LOCK) {
            existing = sInterstitialAd;
        }
        if (existing != null && existing.isReady()) {
            return;
        }
        preloadInterstitialOnUi(activity);
    }

    private static void preloadRewardedIfNeededOnUi(final Activity activity) {
        final StartAppAd existing;
        synchronized (LOCK) {
            existing = sRewardedAd;
        }
        if (existing != null && existing.isReady()) {
            return;
        }
        preloadRewardedOnUi(activity);
    }

    private static void preloadInterstitialOnUi(final Activity activity) {
        if (isActivityGone(activity)) {
            return;
        }
        if (!sInterstitialLoading.compareAndSet(false, true)) {
            return;
        }
        try {
            // Use application context so preloaded StartAppAd survives Activity handoff
            // from LauncherActivity to UnvanquishedActivity cleanly without leaking Activity.
            Context ctx = activity.getApplicationContext();
            StartAppAd ad = new StartAppAd(ctx);
            synchronized (LOCK) {
                sInterstitialAd = ad;
            }
            ad.loadAd(StartAppAd.AdMode.FULLPAGE, new AdEventListener() {
                @Override
                public void onReceiveAd(Ad ignored) {
                    sInterstitialLoading.set(false);
                    Log.d(TAG, "Start.io FULLPAGE interstitial ready");
                }

                @Override
                public void onFailedToReceiveAd(Ad failedAd) {
                    sInterstitialLoading.set(false);
                    String err = (failedAd != null) ? failedAd.getErrorMessage() : "unknown";
                    Log.w(TAG, "Start.io FULLPAGE preload failed: " + err);
                }
            });
        } catch (Throwable t) {
            sInterstitialLoading.set(false);
            Log.w(TAG, "preloadInterstitialOnUi exception: " + t.getMessage());
        }
    }

    private static void preloadRewardedOnUi(final Activity activity) {
        if (isActivityGone(activity)) {
            return;
        }
        if (!sRewardedLoading.compareAndSet(false, true)) {
            return;
        }
        try {
            Context ctx = activity.getApplicationContext();
            StartAppAd ad = new StartAppAd(ctx);
            synchronized (LOCK) {
                sRewardedAd = ad;
            }
            ad.loadAd(StartAppAd.AdMode.REWARDED_VIDEO, new AdEventListener() {
                @Override
                public void onReceiveAd(Ad ignored) {
                    sRewardedFailedLast = false;
                    sRewardedLoading.set(false);
                    Log.d(TAG, "Start.io REWARDED_VIDEO ready");
                }

                @Override
                public void onFailedToReceiveAd(Ad failedAd) {
                    sRewardedFailedLast = true;
                    sRewardedLoading.set(false);
                    String err = (failedAd != null) ? failedAd.getErrorMessage() : "unknown";
                    Log.w(TAG, "Start.io REWARDED_VIDEO preload failed: " + err);
                }
            });
        } catch (Throwable t) {
            sRewardedFailedLast = true;
            sRewardedLoading.set(false);
            Log.w(TAG, "preloadRewardedOnUi exception: " + t.getMessage());
        }
    }

    private static void dispatchNativeRewardGranted() {
        try {
            if (sNativeBound.get()) {
                onRewardGranted();
            }
        } catch (UnsatisfiedLinkError ignored) {
            // Safe when triggered from LauncherActivity before libmain.so is loaded.
        } catch (Throwable t) {
            Log.w(TAG, "onRewardGranted error: " + t.getMessage());
        }
    }

    private static Activity getActiveActivity() {
        Activity activity;
        synchronized (LOCK) {
            activity = sActivityRef.get();
        }
        return isActivityGone(activity) ? null : activity;
    }

    private static boolean isActivityGone(Activity activity) {
        return activity == null || activity.isFinishing() || activity.isDestroyed();
    }
}
