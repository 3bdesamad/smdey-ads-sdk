package com.smdey.ads.sdk.core;

import android.app.Activity;
import android.content.Context;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.libraries.ads.mobile.sdk.MobileAds;
import com.google.android.libraries.ads.mobile.sdk.initialization.InitializationConfig;
import com.smdey.ads.sdk.AdsConfig;
import com.smdey.ads.sdk.AdsSdk;
import com.smdey.ads.sdk.consent.ConsentManager;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class SdkGate {

    public enum State {
        IDLE,
        WAITING_CONSENT,
        WAITING_SAFE_WINDOW,
        INITIALIZING,
        READY,
        FAILED
    }

    private static final long SAFE_STARTUP_WINDOW_MS = 2000L;

    private final Context appContext;
    private final AdsConfig config;
    private final ConsentManager consentManager;
    private final long initTimestamp = SystemClock.elapsedRealtime();
    private final AtomicReference<State> state = new AtomicReference<>(State.IDLE);
    private final AtomicBoolean startupStable = new AtomicBoolean(false);
    private final AtomicBoolean initScheduled = new AtomicBoolean(false);
    private final AtomicBoolean consentDeferred = new AtomicBoolean(false);
    private final List<Runnable> pendingReadyCallbacks = new ArrayList<>();
    private final List<Runnable> pendingFailureCallbacks = new ArrayList<>();

    public SdkGate(@NonNull Context context, @NonNull AdsConfig config, @NonNull ConsentManager consentManager) {
        this.appContext = context.getApplicationContext();
        this.config = config;
        this.consentManager = consentManager;
    }

    public boolean isReady() {
        return state.get() == State.READY;
    }

    @NonNull
    public State getState() {
        return state.get();
    }

    public void ensureInitialized(@NonNull Activity activity, @Nullable Runnable onReady) {
        ensureInitialized(activity, onReady, null);
    }

    public void ensureInitialized(@NonNull Activity activity, @Nullable Runnable onReady, @Nullable Runnable onFailed) {
        if (config.isAdsRemoved()) {
            notifyFailed(onFailed);
            return;
        }

        if (!LifecycleGuard.isActivityValid(activity)) {
            if (config.isDebug()) {
                Log.d(config.getTag(), "⚠️ SDK - Invalid activity. Skipping initialization.");
            }
            notifyFailed(onFailed);
            return;
        }

        if (isReady()) {
            if (onReady != null) {
                AppExecutors.getInstance().mainThread().execute(onReady);
            }
            return;
        }

        if (onReady != null || onFailed != null) {
            synchronized (pendingReadyCallbacks) {
                if (onReady != null) {
                    pendingReadyCallbacks.add(onReady);
                }
                if (onFailed != null) {
                    pendingFailureCallbacks.add(onFailed);
                }
            }
        }

        attemptInitialization(activity);
    }

    public void markStartupStable(@NonNull Activity activity) {
        if (config.isAdsRemoved() || !LifecycleGuard.isActivityValid(activity)) {
            return;
        }

        if (startupStable.compareAndSet(false, true) && config.isDebug()) {
            Log.i(config.getTag(), "✅ SDK - Startup stable.");
        }
        attemptInitialization(activity);
    }

    public void notifyConsentResolved(@NonNull Activity activity) {
        if (config.isAdsRemoved() || !LifecycleGuard.isActivityValid(activity)) {
            return;
        }

        if (config.isDebug()) {
            Log.i(config.getTag(), "✅ SDK - Consent resolved. Can request ads: " + consentManager.canRequestAds());
        }
        attemptInitialization(activity);
    }

    public void shutdown() {
        // No-op: Background threads are centrally managed by AppExecutors
    }

    private void attemptInitialization(@NonNull Activity activity) {
        if (config.isAdsRemoved()) {
            failAndClearPendingCallbacks();
            return;
        }

        if (!LifecycleGuard.isActivityValid(activity)) {
            return;
        }

        if (isReady()) {
            flushPendingCallbacks();
            return;
        }

        if (!consentManager.canRequestAds()) {
            state.set(State.WAITING_CONSENT);
            if (!consentDeferred.compareAndSet(false, true)) {
                return;
            }
            if (config.isDebug()) {
                Log.d(config.getTag(), "⏳ SDK - Waiting for consent. Deferring UMP flow until after first frame...");
            }
            final WeakReference<Activity> activityRef = new WeakReference<>(activity);
            AppExecutors.getInstance().mainThread().execute(() ->
                    Looper.myQueue().addIdleHandler(() -> {
                        if (config.isAdsRemoved()) {
                            consentDeferred.set(false);
                            failAndClearPendingCallbacks();
                            return false;
                        }
                        Activity currentActivity = resolveValidActivity(activityRef);
                        if (currentActivity == null) {
                            consentDeferred.set(false);
                            failAndClearPendingCallbacks();
                            return false;
                        }
                        if (consentManager.canRequestAds()) {
                            consentDeferred.set(false);
                            notifyConsentResolved(currentActivity);
                            return false;
                        }
                        final WeakReference<Activity> consentActivityRef = new WeakReference<>(currentActivity);
                        consentManager.gatherConsent(currentActivity, () -> {
                            consentDeferred.set(false);
                            Activity validActivity = resolveValidActivity(consentActivityRef);
                            if (consentManager.canRequestAds()) {
                                if (validActivity != null) {
                                    notifyConsentResolved(validActivity);
                                } else {
                                    failAndClearPendingCallbacks();
                                }
                            } else {
                                Log.w(config.getTag(), "⚠️ SDK - Consent not granted after UMP flow.");
                                failAndClearPendingCallbacks();
                            }
                        });
                        return false;
                    }));
            return;
        }

        if (!startupStable.get()) {
            state.set(State.WAITING_SAFE_WINDOW);
            if (config.isDebug()) {
                Log.d(config.getTag(), "⏳ SDK - Waiting for safe startup window.");
            }
            return;
        }

        if (state.get() == State.INITIALIZING) {
            return;
        }

        if (!initScheduled.compareAndSet(false, true)) {
            return;
        }

        long elapsed = SystemClock.elapsedRealtime() - initTimestamp;
        long delay = Math.max(0L, SAFE_STARTUP_WINDOW_MS - elapsed); // Safe deferral within 2.0s startup window without extra post-GDPR wait
        state.set(State.WAITING_SAFE_WINDOW);

        Runnable idleInitTask = () -> Looper.myQueue().addIdleHandler(() -> {
            startInitialization();
            return false;
        });

        if (delay > 0L) {
            AppExecutors.getInstance().mainThread().postDelayed(idleInitTask, delay);
        } else {
            AppExecutors.getInstance().mainThread().execute(idleInitTask);
        }
    }

    private void startInitialization() {
        if (config.isAdsRemoved()) {
            initScheduled.set(false);
            failAndClearPendingCallbacks();
            return;
        }

        if (isReady()) {
            initScheduled.set(false);
            flushPendingCallbacks();
            return;
        }

        state.set(State.INITIALIZING);
        if (config.isDebug()) {
            Log.i(config.getTag(), "⏳ SDK - Initialization started (Next-Gen).");
        }

        AppExecutors.getInstance().background().execute(() -> {
            try {
                String appId = config.getAppId();
                InitializationConfig initConfig = new InitializationConfig.Builder(appId).build();

                MobileAds.initialize(appContext, initConfig, initializationStatus ->
                        AppExecutors.getInstance().mainThread().execute(() -> {
                            state.set(State.READY);
                            initScheduled.set(false);
                            if (config.isDebug()) {
                                Log.i(config.getTag(), "✅ SDK - Initialized successfully (Next-Gen).");
                            }
                            flushPendingCallbacks();
                        }));
            } catch (Exception e) {
                AppExecutors.getInstance().mainThread().execute(() -> {
                    state.set(State.FAILED);
                    initScheduled.set(false);
                    failAndClearPendingCallbacks();
                    Log.e(config.getTag(), "❌ SDK - Initialization failed.", e);
                });
            }
        });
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

    private void flushPendingCallbacks() {
        List<Runnable> callbacks;
        synchronized (pendingReadyCallbacks) {
            callbacks = new ArrayList<>(pendingReadyCallbacks);
            pendingReadyCallbacks.clear();
            pendingFailureCallbacks.clear();
        }

        for (Runnable callback : callbacks) {
            AppExecutors.getInstance().mainThread().execute(callback);
        }
    }

    private void failAndClearPendingCallbacks() {
        List<Runnable> failures;
        synchronized (pendingReadyCallbacks) {
            failures = new ArrayList<>(pendingFailureCallbacks);
            pendingReadyCallbacks.clear();
            pendingFailureCallbacks.clear();
        }

        for (Runnable failure : failures) {
            AppExecutors.getInstance().mainThread().execute(failure);
        }
    }

    private void notifyFailed(@Nullable Runnable onFailed) {
        if (onFailed != null) {
            AppExecutors.getInstance().mainThread().execute(onFailed);
        }
    }
}
