package com.smdey.ads.sdk.consent;

import android.app.Activity;
import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.ump.ConsentDebugSettings;
import com.google.android.ump.ConsentInformation;
import com.google.android.ump.ConsentRequestParameters;
import com.google.android.ump.FormError;
import com.google.android.ump.UserMessagingPlatform;
import com.smdey.ads.sdk.AdsConfig;
import com.smdey.ads.sdk.AdsSdk;
import com.smdey.ads.sdk.callbacks.ConsentCallback;
import com.smdey.ads.sdk.core.AppExecutors;
import com.smdey.ads.sdk.core.LifecycleGuard;
import com.smdey.ads.sdk.core.NetworkStateMonitor;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ConsentManager {

    private final Context appContext;
    private final AdsConfig config;
    private final AtomicBoolean isGatheringConsent = new AtomicBoolean(false);
    private final List<ConsentCallback> pendingCallbacks = new ArrayList<>();
    private volatile ConsentInformation consentInformation;

    public ConsentManager(@NonNull Context context, @NonNull AdsConfig config) {
        this.appContext = context.getApplicationContext();
        this.config = config;
    }

    @NonNull
    private ConsentInformation getConsentInformation() {
        ConsentInformation local = consentInformation;
        if (local == null) {
            synchronized (this) {
                local = consentInformation;
                if (local == null) {
                    local = UserMessagingPlatform.getConsentInformation(appContext);
                    consentInformation = local;
                }
            }
        }
        return local;
    }

    public boolean canRequestAds() {
        return getConsentInformation().canRequestAds();
    }

    public void gatherConsent(@NonNull Activity activity, @Nullable ConsentCallback consentCallback) {
        if (!LifecycleGuard.isActivityValid(activity)) {
            if (consentCallback != null) {
                AppExecutors.getInstance().mainThread().execute(consentCallback::onConsentCompleted);
            }
            return;
        }

        enqueueCallback(consentCallback);

        if (!isGatheringConsent.compareAndSet(false, true)) {
            return;
        }

        if (!NetworkStateMonitor.isOnline()) {
            isGatheringConsent.set(false);
            dispatchCallbacks();
            return;
        }

        final ConsentInformation info = getConsentInformation();
        final WeakReference<Activity> activityRef = new WeakReference<>(activity);
        ConsentRequestParameters params = getConsentRequestParameters(activity);

        info.requestConsentInfoUpdate(
                activity,
                params,
                () -> {
                    if (config.isDebug()) {
                        Log.i(config.getTag(), "✅ Consent - Info update succeeded. Status: "
                                + info.getConsentStatus()
                                + ", canRequestAds: " + info.canRequestAds());
                    }
                    Activity validActivity = resolveValidActivity(activityRef);
                    if (validActivity == null) {
                        isGatheringConsent.set(false);
                        dispatchCallbacks();
                        return;
                    }
                    UserMessagingPlatform.loadAndShowConsentFormIfRequired(
                            validActivity,
                            (FormError formError) -> {
                                isGatheringConsent.set(false);
                                if (formError != null) {
                                    Log.w(config.getTag(), "❌ Consent - Form error "
                                            + formError.getErrorCode() + ": " + formError.getMessage());
                                } else if (config.isDebug()) {
                                    Log.i(config.getTag(), "✅ Consent - Form dismissed or not required. canRequestAds: "
                                            + info.canRequestAds());
                                }
                                dispatchCallbacks();
                            }
                    );
                },
                (formError) -> {
                    isGatheringConsent.set(false);
                    Log.w(config.getTag(), "❌ Consent - Info update failed "
                            + formError.getErrorCode() + ": " + formError.getMessage());
                    dispatchCallbacks();
                }
        );
    }

    public void reset() {
        getConsentInformation().reset();
    }

    public boolean isPrivacyOptionsRequired() {
        return getConsentInformation().getPrivacyOptionsRequirementStatus()
                == ConsentInformation.PrivacyOptionsRequirementStatus.REQUIRED;
    }

    public void showPrivacyOptions(@NonNull Activity activity, @Nullable ConsentCallback consentCallback) {
        if (!LifecycleGuard.isActivityValid(activity)) {
            if (consentCallback != null) {
                AppExecutors.getInstance().mainThread().execute(consentCallback::onConsentCompleted);
            }
            return;
        }
        UserMessagingPlatform.showPrivacyOptionsForm(
                activity,
                formError -> {
                    if (formError != null) {
                        Log.w(config.getTag(), "❌ Consent - Privacy options error "
                                + formError.getErrorCode() + ": " + formError.getMessage());
                    }
                    if (consentCallback != null) {
                        AppExecutors.getInstance().mainThread().execute(consentCallback::onConsentCompleted);
                    }
                }
        );
    }

    @Nullable
    private Activity resolveValidActivity(@NonNull WeakReference<Activity> activityRef) {
        Activity activity = activityRef.get();
        if (LifecycleGuard.isActivityValid(activity)) {
            return activity;
        }
        if (AdsSdk.isInitialized()) {
            Activity current = AdsSdk.getInstance().getCurrentActivity();
            if (LifecycleGuard.isActivityValid(current)) {
                return current;
            }
        }
        return null;
    }

    private ConsentRequestParameters getConsentRequestParameters(Activity activity) {
        ConsentRequestParameters.Builder paramsBuilder = new ConsentRequestParameters.Builder();
        if (config.isDebug()) {
            ConsentDebugSettings.Builder debugBuilder = new ConsentDebugSettings.Builder(activity)
                    .setDebugGeography(ConsentDebugSettings.DebugGeography.DEBUG_GEOGRAPHY_EEA);
            if (config.getTestDeviceId() != null && !config.getTestDeviceId().isEmpty()) {
                debugBuilder.addTestDeviceHashedId(config.getTestDeviceId());
            }
            paramsBuilder.setConsentDebugSettings(debugBuilder.build());
        }
        return paramsBuilder.build();
    }

    private void enqueueCallback(@Nullable ConsentCallback consentCallback) {
        if (consentCallback == null) {
            return;
        }
        synchronized (pendingCallbacks) {
            pendingCallbacks.add(consentCallback);
        }
    }

    private void dispatchCallbacks() {
        List<ConsentCallback> callbacks;
        synchronized (pendingCallbacks) {
            callbacks = new ArrayList<>(pendingCallbacks);
            pendingCallbacks.clear();
        }

        AppExecutors.getInstance().mainThread().execute(() -> {
            for (ConsentCallback callback : callbacks) {
                callback.onConsentCompleted();
            }
        });
    }
}
