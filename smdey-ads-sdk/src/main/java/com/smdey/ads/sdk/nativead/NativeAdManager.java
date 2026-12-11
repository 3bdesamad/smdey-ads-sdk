package com.smdey.ads.sdk.nativead;

import android.app.Activity;
import android.util.Log;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.libraries.ads.mobile.sdk.common.LoadAdError;
import com.google.android.libraries.ads.mobile.sdk.nativead.NativeAd;
import com.google.android.libraries.ads.mobile.sdk.nativead.NativeAdLoader;
import com.google.android.libraries.ads.mobile.sdk.nativead.NativeAdLoaderCallback;
import com.google.android.libraries.ads.mobile.sdk.nativead.NativeAdRequest;
import com.smdey.ads.sdk.AdsConfig;
import com.smdey.ads.sdk.consent.ConsentManager;
import com.smdey.ads.sdk.core.AppExecutors;
import com.smdey.ads.sdk.core.LifecycleGuard;
import com.smdey.ads.sdk.core.NetworkStateMonitor;
import com.smdey.ads.sdk.core.SdkGate;

import java.lang.ref.WeakReference;
import java.util.Collections;

public final class NativeAdManager {

    /**
     * Callback for asynchronous Native ad load requests.
     * Guaranteed to execute on the Android UI (Main) thread.
     */
    public interface OnNativeAdLoadedListener {
        @MainThread
        void onAdLoaded(@NonNull NativeAd nativeAd);

        @MainThread
        void onAdFailedToLoad(@Nullable LoadAdError error);
    }

    private final AdsConfig config;
    private final SdkGate sdkGate;
    private final ConsentManager consentManager;

    public NativeAdManager(@NonNull AdsConfig config,
                           @NonNull SdkGate sdkGate,
                           @NonNull ConsentManager consentManager) {
        this.config = config;
        this.sdkGate = sdkGate;
        this.consentManager = consentManager;
    }

    public void load(@NonNull Activity activity, @NonNull OnNativeAdLoadedListener listener) {
        if (!LifecycleGuard.isActivityValid(activity)) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⚠️ NativeAd - Activity is invalid or finishing. Aborting load.");
            }
            listener.onAdFailedToLoad(null);
            return;
        }

        if (config.isAdsRemoved()) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "💎 NativeAd - Ads removed (VIP user).");
            }
            listener.onAdFailedToLoad(null);
            return;
        }

        if (!config.isNativeEnabled()) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⚠️ NativeAd - Format is disabled in config.");
            }
            listener.onAdFailedToLoad(null);
            return;
        }

        if (!NetworkStateMonitor.isOnline()) {
            listener.onAdFailedToLoad(null);
            return;
        }

        String adUnitId = config.getNativeId();
        if (adUnitId == null || adUnitId.trim().isEmpty()) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⚠️ NativeAd - No ad unit ID configured.");
            }
            listener.onAdFailedToLoad(null);
            return;
        }

        final WeakReference<Activity> activityRef = new WeakReference<>(activity);
        sdkGate.ensureInitialized(
                activity,
                () -> {
                    Activity currentActivity = activityRef.get();
                    if (!LifecycleGuard.isActivityValid(currentActivity)) {
                        return;
                    }

                    if (config.isAdsRemoved() || !NetworkStateMonitor.isOnline() || !consentManager.canRequestAds()) {
                        listener.onAdFailedToLoad(null);
                        return;
                    }

                    if (config.isDebug()) {
                        Log.i(config.getTag(), "⏳ NativeAd - Requesting ad: " + adUnitId);
                    }

                    NativeAdRequest request = new NativeAdRequest.Builder(
                            adUnitId,
                            Collections.singletonList(NativeAd.NativeAdType.NATIVE)
                    ).build();

                    NativeAdLoader.load(request, new NativeAdLoaderCallback() {
                        @Override
                        public void onNativeAdLoaded(@NonNull NativeAd nativeAd) {
                            AppExecutors.getInstance().mainThread().execute(() -> {
                                Activity validActivity = activityRef.get();
                                if (!LifecycleGuard.isActivityValid(validActivity) || config.isAdsRemoved()) {
                                    nativeAd.destroy();
                                    return;
                                }
                                if (config.isDebug()) {
                                    Log.i(config.getTag(), "✅ NativeAd - Successfully loaded: " + adUnitId);
                                }
                                listener.onAdLoaded(nativeAd);
                            });
                        }

                        @Override
                        public void onAdFailedToLoad(@NonNull LoadAdError loadAdError) {
                            AppExecutors.getInstance().mainThread().execute(() -> {
                                Log.w(config.getTag(), "❌ NativeAd - Load failed: " + loadAdError.getMessage()
                                        + " (code: " + loadAdError.getCode() + ")");
                                listener.onAdFailedToLoad(loadAdError);
                            });
                        }
                    });
                },
                () -> listener.onAdFailedToLoad(null)
        );
    }
}
