package com.smdey.ads.sdk.rewarded;

import android.app.Activity;
import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.libraries.ads.mobile.sdk.common.AdLoadCallback;
import com.google.android.libraries.ads.mobile.sdk.common.AdRequest;
import com.google.android.libraries.ads.mobile.sdk.common.FullScreenContentError;
import com.google.android.libraries.ads.mobile.sdk.common.LoadAdError;
import com.google.android.libraries.ads.mobile.sdk.rewarded.RewardedAd;
import com.google.android.libraries.ads.mobile.sdk.rewarded.RewardedAdEventCallback;
import com.smdey.ads.sdk.AdsConfig;
import com.smdey.ads.sdk.callbacks.OnRewardEarnedListener;
import com.smdey.ads.sdk.consent.ConsentManager;
import com.smdey.ads.sdk.core.AppExecutors;
import com.smdey.ads.sdk.core.FullScreenAdCoordinator;
import com.smdey.ads.sdk.core.LifecycleGuard;
import com.smdey.ads.sdk.core.NetworkStateMonitor;
import com.smdey.ads.sdk.core.SdkGate;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public final class RewardedManager {

    private static final long CACHE_TTL_MS = 55L * 60L * 1000L;

    /**
     * Callback for asynchronous Rewarded ad load requests.
     * Guaranteed to execute on the Android UI (Main) thread.
     */
    public interface OnLoadListener {
        @MainThread
        void onLoaded();

        @MainThread
        void onFailed();
    }

    private final AdsConfig config;
    private final SdkGate sdkGate;
    private final ConsentManager consentManager;
    private final FullScreenAdCoordinator fullScreenCoordinator;
    private final AppExecutors executors = AppExecutors.getInstance();
    private final AtomicBoolean loading = new AtomicBoolean(false);
    private final AtomicBoolean showing = new AtomicBoolean(false);
    private final List<OnLoadListener> pendingLoadListeners = new ArrayList<>();
    private volatile RewardedAd rewardedAd;
    private volatile long lastLoadTimestamp = 0L;

    public RewardedManager(@NonNull AdsConfig config,
                           @NonNull SdkGate sdkGate,
                           @Nullable ConsentManager consentManager,
                           @NonNull FullScreenAdCoordinator fullScreenCoordinator) {
        this.config = config;
        this.sdkGate = sdkGate;
        this.consentManager = consentManager;
        this.fullScreenCoordinator = fullScreenCoordinator;
    }

    public RewardedManager(@NonNull AdsConfig config, @NonNull SdkGate sdkGate) {
        this(config, sdkGate, null, new FullScreenAdCoordinator());
    }

    public boolean isAdReady() {
        if (rewardedAd != null && !wasLoadTimeLessThanTTL()) {
            rewardedAd = null;
            lastLoadTimestamp = 0L;
            if (config.isDebug()) {
                Log.d(config.getTag(), "⌛ Rewarded - Cached ad expired (>55m). Discarding.");
            }
        }
        return rewardedAd != null && !config.isAdsRemoved();
    }

    public void clearCachedAd() {
        executors.mainThread().execute(() -> {
            rewardedAd = null;
            lastLoadTimestamp = 0L;
            dispatchLoadFailed();
        });
    }

    public void onActivityDestroyed(@NonNull Activity activity) {
        if (config.isAdsRemoved()) {
            rewardedAd = null;
            lastLoadTimestamp = 0L;
        }
    }

    public void preloadAd(@NonNull Context context) {
        loadAd(context, null);
    }

    public void loadAd(@NonNull Context context, @Nullable OnLoadListener listener) {
        String adUnitId = config.getRewardedId();
        if (config.isAdsRemoved() || !config.isRewardedEnabled() || adUnitId == null || adUnitId.isEmpty()) {
            if (config.isAdsRemoved()) {
                rewardedAd = null;
            }
            notifyFailed(listener);
            return;
        }

        if (isAdReady()) {
            notifyLoaded(listener);
            return;
        }

        if (!NetworkStateMonitor.isOnline()) {
            notifyFailed(listener);
            return;
        }

        if (consentManager != null && !consentManager.canRequestAds()) {
            Activity activity = (context instanceof Activity) ? (Activity) context : null;
            if (LifecycleGuard.isActivityValid(activity)) {
                if (config.isDebug()) {
                    Log.i(config.getTag(), "⏳ Rewarded - Waiting for consent before loading...");
                }
                final WeakReference<Activity> activityRef = new WeakReference<>(activity);
                final Context appContext = context.getApplicationContext();
                consentManager.gatherConsent(activity, () -> {
                    Activity currentActivity = activityRef.get();
                    if (consentManager.canRequestAds()) {
                        if (LifecycleGuard.isActivityValid(currentActivity)) {
                            sdkGate.notifyConsentResolved(currentActivity);
                            loadAd(currentActivity, listener);
                        } else {
                            loadAd(appContext, listener);
                        }
                    } else {
                        notifyFailed(listener);
                    }
                });
                return;
            }
            notifyFailed(listener);
            return;
        }

        if (!sdkGate.isReady()) {
            Activity activity = (context instanceof Activity) ? (Activity) context : null;
            if (LifecycleGuard.isActivityValid(activity)) {
                if (config.isDebug()) {
                    Log.i(config.getTag(), "⏳ Rewarded - SDK initializing. Waiting for readiness before loading...");
                }
                final WeakReference<Activity> activityRef = new WeakReference<>(activity);
                final Context appContext = context.getApplicationContext();
                sdkGate.ensureInitialized(
                        activity,
                        () -> {
                            Activity currentActivity = activityRef.get();
                            loadAd(LifecycleGuard.isActivityValid(currentActivity) ? currentActivity : appContext, listener);
                        },
                        () -> notifyFailed(listener)
                );
                return;
            }
            notifyFailed(listener);
            return;
        }

        enqueueLoadListener(listener);
        if (!loading.compareAndSet(false, true)) {
            return;
        }

        AdRequest request = new AdRequest.Builder(adUnitId).build();
        RewardedAd.load(request, new AdLoadCallback<RewardedAd>() {
            @Override
            public void onAdLoaded(@NonNull RewardedAd ad) {
                executors.mainThread().execute(() -> {
                    if (config.isAdsRemoved()) {
                        rewardedAd = null;
                        lastLoadTimestamp = 0L;
                        loading.set(false);
                        dispatchLoadFailed();
                        return;
                    }
                    rewardedAd = ad;
                    lastLoadTimestamp = SystemClock.elapsedRealtime();
                    loading.set(false);
                    if (config.isDebug()) {
                        Log.i(config.getTag(), "✅ Rewarded - Loaded successfully (Next-Gen).");
                    }
                    dispatchLoadSuccess();
                });
            }

            @Override
            public void onAdFailedToLoad(@NonNull LoadAdError loadAdError) {
                executors.mainThread().execute(() -> {
                    rewardedAd = null;
                    lastLoadTimestamp = 0L;
                    loading.set(false);
                    Log.w(config.getTag(), "❌ Rewarded - Failed to load: " + loadAdError.getMessage());
                    dispatchLoadFailed();
                });
            }
        });
    }

    public void showAd(@NonNull Activity activity, @NonNull OnRewardEarnedListener rewardListener) {
        if (config.isAdsRemoved()) {
            rewardedAd = null;
            lastLoadTimestamp = 0L;
            return;
        }

        if (!LifecycleGuard.isActivityValid(activity) || !config.isRewardedEnabled() || !isAdReady()) {
            Log.w(config.getTag(), "⚠️ Rewarded - Not ready to show.");
            return;
        }

        if (showing.get() || fullScreenCoordinator.isFullScreenShowing()) {
            Log.w(config.getTag(), "⏳ Rewarded - Another full-screen ad is already showing. Suppressing.");
            return;
        }

        if (!fullScreenCoordinator.tryAcquireShowLock()) {
            Log.w(config.getTag(), "⏳ Rewarded - Could not acquire full-screen lock. Suppressing.");
            return;
        }

        final Context appContext = activity.getApplicationContext();
        RewardedAd ad = rewardedAd;
        rewardedAd = null;
        lastLoadTimestamp = 0L;

        ad.setAdEventCallback(new RewardedAdEventCallback() {
            @Override
            public void onAdShowedFullScreenContent() {
                showing.set(true);
                if (config.isDebug()) {
                    Log.i(config.getTag(), "✅ Rewarded - Ad showed.");
                }
            }

            @Override
            public void onAdDismissedFullScreenContent() {
                executors.mainThread().execute(() -> {
                    showing.set(false);
                    fullScreenCoordinator.releaseShowLock();
                    if (config.isDebug()) {
                        Log.i(config.getTag(), "✅ Rewarded - Dismissed.");
                    }
                    loadAd(appContext, null);
                });
            }

            @Override
            public void onAdFailedToShowFullScreenContent(@NonNull FullScreenContentError error) {
                executors.mainThread().execute(() -> {
                    showing.set(false);
                    fullScreenCoordinator.releaseShowLock();
                    Log.w(config.getTag(), "❌ Rewarded - Failed to show: " + error.getMessage());
                });
            }
        });

        showing.set(true);
        try {
            ad.show(activity, rewardItem -> executors.mainThread().execute(() -> {
                int amount = rewardItem != null ? rewardItem.getAmount() : 1;
                String type = rewardItem != null && rewardItem.getType() != null ? rewardItem.getType() : "reward";
                if (config.isDebug()) {
                    Log.i(config.getTag(), "🎁 Rewarded - Reward earned: " + amount + " " + type);
                }
                rewardListener.onUserEarnedReward(amount, type);
            }));
        } catch (Exception e) {
            showing.set(false);
            fullScreenCoordinator.releaseShowLock();
            Log.e(config.getTag(), "❌ Rewarded - Failed to show ad synchronously.", e);
        }
    }

    private void enqueueLoadListener(@Nullable OnLoadListener listener) {
        if (listener == null) {
            return;
        }
        synchronized (pendingLoadListeners) {
            pendingLoadListeners.add(listener);
        }
    }

    private void dispatchLoadSuccess() {
        List<OnLoadListener> listeners;
        synchronized (pendingLoadListeners) {
            listeners = new ArrayList<>(pendingLoadListeners);
            pendingLoadListeners.clear();
        }
        for (OnLoadListener listener : listeners) {
            listener.onLoaded();
        }
    }

    private void dispatchLoadFailed() {
        List<OnLoadListener> listeners;
        synchronized (pendingLoadListeners) {
            listeners = new ArrayList<>(pendingLoadListeners);
            pendingLoadListeners.clear();
        }
        for (OnLoadListener listener : listeners) {
            listener.onFailed();
        }
    }

    private void notifyLoaded(@Nullable OnLoadListener listener) {
        if (listener != null) {
            executors.mainThread().execute(listener::onLoaded);
        }
    }

    private void notifyFailed(@Nullable OnLoadListener listener) {
        if (listener != null) {
            executors.mainThread().execute(listener::onFailed);
        }
    }

    private boolean wasLoadTimeLessThanTTL() {
        return lastLoadTimestamp > 0L && (SystemClock.elapsedRealtime() - lastLoadTimestamp) < CACHE_TTL_MS;
    }
}
