package com.smdey.ads.sdk.appopen;

import android.app.Activity;
import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import android.view.View;
import android.view.ViewTreeObserver;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.libraries.ads.mobile.sdk.appopen.AppOpenAd;
import com.google.android.libraries.ads.mobile.sdk.appopen.AppOpenAdEventCallback;
import com.google.android.libraries.ads.mobile.sdk.common.AdLoadCallback;
import com.google.android.libraries.ads.mobile.sdk.common.AdRequest;
import com.google.android.libraries.ads.mobile.sdk.common.FullScreenContentError;
import com.google.android.libraries.ads.mobile.sdk.common.LoadAdError;
import com.smdey.ads.sdk.AdsConfig;
import com.smdey.ads.sdk.callbacks.OpenAdVisibilityControl;
import com.smdey.ads.sdk.consent.ConsentManager;
import com.smdey.ads.sdk.core.AppExecutors;
import com.smdey.ads.sdk.core.FullScreenAdCoordinator;
import com.smdey.ads.sdk.core.LifecycleGuard;
import com.smdey.ads.sdk.core.NetworkStateMonitor;
import com.smdey.ads.sdk.core.SdkGate;

import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicBoolean;

public final class AppOpenManager {

    private static final long CACHE_TTL_MS = 4L * 60L * 60L * 1000L;

    private final AdsConfig config;
    private final SdkGate sdkGate;
    private final ConsentManager consentManager;
    private final FullScreenAdCoordinator fullScreenCoordinator;
    private final AppExecutors executors = AppExecutors.getInstance();
    private final AtomicBoolean preloadScheduled = new AtomicBoolean(false);
    private final AtomicBoolean loading = new AtomicBoolean(false);
    private final AtomicBoolean showing = new AtomicBoolean(false);
    private final AtomicBoolean waitingForFocus = new AtomicBoolean(false);

    private volatile AppOpenAd appOpenAd;
    private volatile long lastLoadTimestamp = 0;
    private volatile long lastShowTimestamp = 0;
    private volatile boolean hasEnteredBackground = false;
    private WeakReference<OpenAdVisibilityControl> visibilityControlRef;
    private Runnable onAppOpenShowingHook;
    private Runnable onAppOpenDismissedHook;
    private WeakReference<Activity> waitingActivityRef;
    private WeakReference<View> waitingDecorViewRef;
    private ViewTreeObserver.OnWindowFocusChangeListener activeFocusListener;
    private Runnable activeFocusTimeout;

    public AppOpenManager(@NonNull AdsConfig config,
                          @NonNull SdkGate sdkGate,
                          @NonNull ConsentManager consentManager,
                          @NonNull FullScreenAdCoordinator fullScreenCoordinator) {
        this.config = config;
        this.sdkGate = sdkGate;
        this.consentManager = consentManager;
        this.fullScreenCoordinator = fullScreenCoordinator;
    }

    public void setBannerLockCallbacks(@Nullable Runnable onShowing, @Nullable Runnable onDismissed) {
        this.onAppOpenShowingHook = onShowing;
        this.onAppOpenDismissedHook = onDismissed;
    }

    public boolean isAdAvailable() {
        return appOpenAd != null && wasLoadTimeLessThanTTL();
    }

    public boolean isShowing() {
        return showing.get();
    }

    public boolean isLoading() {
        return loading.get();
    }

    public boolean isCooldownActive() {
        return SystemClock.elapsedRealtime() - lastShowTimestamp < config.getAppOpenCooldownMs();
    }

    public long getRemainingCooldownMs() {
        long elapsed = SystemClock.elapsedRealtime() - lastShowTimestamp;
        return Math.max(0L, config.getAppOpenCooldownMs() - elapsed);
    }

    public void setAdVisibilityControl(@Nullable OpenAdVisibilityControl control) {
        this.visibilityControlRef = control != null ? new WeakReference<>(control) : null;
    }

    public void clearCachedAd() {
        executors.mainThread().execute(() -> {
            appOpenAd = null;
            lastLoadTimestamp = 0L;
            clearFocusWait();
        });
    }

    public void onActivityDestroyed(@NonNull Activity activity) {
        Activity waiting = waitingActivityRef != null ? waitingActivityRef.get() : null;
        if (waiting == activity) {
            clearFocusWait();
        }
    }

    public void scheduleFirstPreloadIfAllowed(@NonNull Activity activity) {
        if (!LifecycleGuard.isActivityValid(activity)) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⚠️ App Open - Invalid activity. Skipping preload.");
            }
            return;
        }

        if (config.isAdsRemoved()) {
            appOpenAd = null;
            if (config.isDebug()) {
                Log.d(config.getTag(), "⚠️ App Open - Ads removed. Skipping preload.");
            }
            return;
        }

        if (!config.isAppOpenEnabled() || config.getAppOpenId() == null || config.getAppOpenId().isEmpty()) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⚠️ App Open - Feature disabled or ad unit missing. Skipping preload.");
            }
            return;
        }

        if (!sdkGate.isReady()) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⏳ App Open - SDK not ready. Waiting before preload.");
            }
            final WeakReference<Activity> activityRef = new WeakReference<>(activity);
            sdkGate.ensureInitialized(activity, () -> {
                Activity currentActivity = activityRef.get();
                if (LifecycleGuard.isActivityValid(currentActivity)) {
                    scheduleFirstPreloadIfAllowed(currentActivity);
                }
            });
            return;
        }

        if (!consentManager.canRequestAds()) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⏳ App Open - Consent not ready. Skipping preload.");
            }
            return;
        }

        if (!preloadScheduled.compareAndSet(false, true)) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⏳ App Open - Preload is already scheduled.");
            }
            return;
        }

        final Context appContext = activity.getApplicationContext();
        long delay = config.getAppOpenPreloadDelayMs();
        if (config.isDebug()) {
            Log.i(config.getTag(), "⏳ App Open - Preload scheduled in " + delay + " ms.");
        }
        executors.mainThread().postDelayed(() -> {
            preloadScheduled.set(false);
            requestPreload(appContext);
        }, delay);
    }

    public void requestPreload(@NonNull Context context) {
        preloadAd(context);
    }

    public void preloadAd(@NonNull Context context) {
        if (config.isAdsRemoved()) {
            appOpenAd = null;
            return;
        }

        if (!config.isAppOpenEnabled() || config.getAppOpenId() == null || config.getAppOpenId().isEmpty()) {
            return;
        }

        if (!NetworkStateMonitor.isOnline()) {
            return;
        }

        if (!consentManager.canRequestAds()) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⏳ App Open - Consent not ready. Skipping preload.");
            }
            return;
        }

        if (!sdkGate.isReady()) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⏳ App Open - SDK not ready. Skipping preload.");
            }
            return;
        }

        if (isAdAvailable()) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "✅ App Open - Cached ad already available.");
            }
            return;
        }

        if (!loading.compareAndSet(false, true)) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⏳ App Open - Load already in progress.");
            }
            return;
        }

        if (config.isDebug()) {
            Log.i(config.getTag(), "⏳ App Open - Loading ad...");
        }
        AdRequest request = new AdRequest.Builder(config.getAppOpenId()).build();
        AppOpenAd.load(request, new AdLoadCallback<AppOpenAd>() {
            @Override
            public void onAdLoaded(@NonNull AppOpenAd ad) {
                executors.mainThread().execute(() -> {
                    if (config.isAdsRemoved()) {
                        appOpenAd = null;
                        loading.set(false);
                        return;
                    }
                    appOpenAd = ad;
                    lastLoadTimestamp = SystemClock.elapsedRealtime();
                    loading.set(false);
                    if (config.isDebug()) {
                        Log.i(config.getTag(), "✅ App Open - Ad loaded successfully (Next-Gen).");
                    }
                });
            }

            @Override
            public void onAdFailedToLoad(@NonNull LoadAdError loadAdError) {
                executors.mainThread().execute(() -> {
                    loading.set(false);
                    Log.w(config.getTag(), "❌ App Open - Failed to load ad: " + loadAdError.getMessage());
                });
            }
        });
    }

    public void showAdIfAvailable(@NonNull Activity activity) {
        showIfAvailable(activity);
    }

    public void showIfAvailable(@NonNull Activity activity) {
        if (config.isAdsRemoved()) {
            appOpenAd = null;
            return;
        }

        if (!LifecycleGuard.isActivityValid(activity) || !config.isAppOpenEnabled()) {
            return;
        }

        if (!sdkGate.isReady()) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⏳ App Open - SDK not ready. Skipping show.");
            }
            return;
        }

        if (!consentManager.canRequestAds()) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⚠️ App Open - Consent not ready. Skipping show.");
            }
            return;
        }

        if (showing.get() || fullScreenCoordinator.isFullScreenShowing()) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⏳ App Open - Another full-screen ad is already showing. Suppressing.");
            }
            return;
        }

        if (isCooldownActive()) {
            if (config.isDebug()) {
                long remaining = getRemainingCooldownMs();
                long seconds = (remaining + 999L) / 1000L;
                Log.d(config.getTag(), "⏳ App Open - Cooldown active: " + remaining + " ms (~" + seconds + "s left). Skipping show.");
            }
            return;
        }

        if (config.isActivityExcludedFromAppOpen(activity.getClass())) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⏳ App Open - Suppressed: " + activity.getClass().getSimpleName() + " is excluded in AdsConfig.");
            }
            return;
        }

        OpenAdVisibilityControl control = visibilityControlRef != null ? visibilityControlRef.get() : null;
        if (control != null && !control.canShowOpenAd()) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⏳ App Open - Suppressed by VisibilityControl.");
            }
            return;
        }

        final Context appContext = activity.getApplicationContext();
        AppOpenAd adToShow = appOpenAd;
        if (adToShow == null || !isAdAvailable()) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⚠️ App Open - No cached ad available. Preloading...");
            }
            requestPreload(appContext);
            return;
        }

        if (!activity.hasWindowFocus()) {
            if (!waitingForFocus.compareAndSet(false, true)) {
                if (config.isDebug()) {
                    Log.d(config.getTag(), "⏳ App Open - Already waiting for window focus.");
                }
                return;
            }
            if (config.isDebug()) {
                Log.d(config.getTag(), "⏳ App Open - Waiting for window focus before showing...");
            }
            View decorView = activity.getWindow() != null ? activity.getWindow().peekDecorView() : null;
            if (decorView != null) {
                ViewTreeObserver vto = decorView.getViewTreeObserver();
                if (vto.isAlive()) {
                    final WeakReference<Activity> activityRef = new WeakReference<>(activity);
                    final WeakReference<View> decorRef = new WeakReference<>(decorView);
                    waitingActivityRef = activityRef;
                    waitingDecorViewRef = decorRef;

                    activeFocusListener = hasFocus -> {
                        if (hasFocus) {
                            clearFocusWait();
                            Activity currentActivity = activityRef.get();
                            if (LifecycleGuard.isActivityValid(currentActivity) && currentActivity.hasWindowFocus()) {
                                showIfAvailable(currentActivity);
                            }
                        }
                    };

                    activeFocusTimeout = () -> {
                        clearFocusWait();
                        Activity currentActivity = activityRef.get();
                        if (LifecycleGuard.isActivityValid(currentActivity) && currentActivity.hasWindowFocus()) {
                            showIfAvailable(currentActivity);
                        }
                    };

                    vto.addOnWindowFocusChangeListener(activeFocusListener);
                    executors.mainThread().postDelayed(activeFocusTimeout, 1000L);
                    return;
                }
            }
            waitingForFocus.set(false);
            return;
        }

        if (!fullScreenCoordinator.tryAcquireShowLock()) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⏳ App Open - Could not acquire full-screen lock. Suppressing.");
            }
            return;
        }

        appOpenAd = null;

        adToShow.setAdEventCallback(new AppOpenAdEventCallback() {
            @Override
            public void onAdShowedFullScreenContent() {
                executors.mainThread().execute(() -> {
                    showing.set(true);
                    lastShowTimestamp = SystemClock.elapsedRealtime();
                    if (onAppOpenShowingHook != null) {
                        onAppOpenShowingHook.run();
                    }
                    OpenAdVisibilityControl currentControl = visibilityControlRef != null ? visibilityControlRef.get() : null;
                    if (currentControl != null) {
                        currentControl.hideBannerAd();
                        if (config.isDebug()) {
                            Log.i(config.getTag(), "ℹ️ Banner - Temporarily hidden for App Open.");
                        }
                    }
                    if (config.isDebug()) {
                        Log.i(config.getTag(), "✅ App Open - Showing ad.");
                    }
                });
            }

            @Override
            public void onAdDismissedFullScreenContent() {
                executors.mainThread().execute(() -> {
                    if (onAppOpenDismissedHook != null) {
                        onAppOpenDismissedHook.run();
                    }
                    OpenAdVisibilityControl currentControl = visibilityControlRef != null ? visibilityControlRef.get() : null;
                    if (currentControl != null) {
                        currentControl.showBannerAd();
                        if (config.isDebug()) {
                            Log.i(config.getTag(), "ℹ️ Banner - Restored after App Open.");
                        }
                    }

                    showing.set(false);
                    fullScreenCoordinator.releaseShowLock();
                    lastShowTimestamp = SystemClock.elapsedRealtime();
                    if (config.isDebug()) {
                        Log.i(config.getTag(), "✅ App Open - Ad dismissed. Cooldown started: " + config.getAppOpenCooldownMs() + " ms (" + (config.getAppOpenCooldownMs() / 1000L) + "s).");
                    }

                    requestPreload(appContext);
                });
            }

            @Override
            public void onAdFailedToShowFullScreenContent(@NonNull FullScreenContentError adError) {
                executors.mainThread().execute(() -> {
                    if (onAppOpenDismissedHook != null) {
                        onAppOpenDismissedHook.run();
                    }
                    OpenAdVisibilityControl currentControl = visibilityControlRef != null ? visibilityControlRef.get() : null;
                    if (currentControl != null) {
                        currentControl.showBannerAd();
                    }

                    showing.set(false);
                    fullScreenCoordinator.releaseShowLock();
                    Log.w(config.getTag(), "❌ App Open - Failed to show ad: " + adError.getMessage());
                    requestPreload(appContext);
                });
            }
        });

        try {
            adToShow.show(activity);
        } catch (Exception e) {
            Log.e(config.getTag(), "❌ App Open - Exception showing ad: " + e.getMessage(), e);
            if (onAppOpenDismissedHook != null) {
                onAppOpenDismissedHook.run();
            }
            showing.set(false);
            fullScreenCoordinator.releaseShowLock();
            requestPreload(appContext);
        }
    }

    public void onAppForegrounded(@NonNull Activity activity) {
        if (!hasEnteredBackground) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⚠️ App Open - Cold launch. Skipping first show.");
            }
            return;
        }

        if (config.isActivityExcludedFromAppOpen(activity.getClass())) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⏳ App Open - Suppressed: " + activity.getClass().getSimpleName() + " is excluded in AdsConfig on foreground.");
            }
            return;
        }

        OpenAdVisibilityControl control = visibilityControlRef != null ? visibilityControlRef.get() : null;
        if (control != null && !control.canShowOpenAd()) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⏳ App Open - Suppressed by VisibilityControl on foreground.");
            }
            return;
        }

        showIfAvailable(activity);
    }

    public void onAppBackgrounded(@NonNull Context context) {
        hasEnteredBackground = true;
        clearFocusWait();
        if (config.isDebug()) {
            long remaining = getRemainingCooldownMs();
            long seconds = (remaining + 999L) / 1000L;
            String cooldownInfo = isCooldownActive()
                    ? "Cooldown active: " + remaining + " ms (~" + seconds + "s left)"
                    : "Cooldown: expired / ready to show";
            Log.d(config.getTag(), "ℹ️ App Open - Entered background (cached=" + isAdAvailable() + " | " + cooldownInfo + ").");
        }
    }

    private void clearFocusWait() {
        waitingForFocus.set(false);
        if (activeFocusTimeout != null) {
            executors.mainThread().removeCallbacks(activeFocusTimeout);
            activeFocusTimeout = null;
        }
        if (activeFocusListener != null) {
            View decorView = waitingDecorViewRef != null ? waitingDecorViewRef.get() : null;
            if (decorView != null) {
                ViewTreeObserver vto = decorView.getViewTreeObserver();
                if (vto.isAlive()) {
                    vto.removeOnWindowFocusChangeListener(activeFocusListener);
                }
            }
            activeFocusListener = null;
        }
        waitingActivityRef = null;
        waitingDecorViewRef = null;
    }

    private boolean wasLoadTimeLessThanTTL() {
        return SystemClock.elapsedRealtime() - lastLoadTimestamp < CACHE_TTL_MS;
    }
}
