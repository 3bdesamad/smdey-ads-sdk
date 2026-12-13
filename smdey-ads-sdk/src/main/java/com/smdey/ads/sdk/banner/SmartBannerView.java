package com.smdey.ads.sdk.banner;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;

import com.smdey.ads.sdk.AdsConfig;
import com.smdey.ads.sdk.AdsSdk;
import com.smdey.ads.sdk.core.LifecycleGuard;
import com.smdey.ads.sdk.core.NetworkStateMonitor;

public final class SmartBannerView extends FrameLayout implements DefaultLifecycleObserver {

    private static final Object LOAD_TOKEN = new Object();
    private static final Object APP_OPEN_BRIDGE_TOKEN = new Object();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private LinearLayout adContainer;
    private ShimmerSkeletonView shimmerSkeletonView;
    private BannerManager bannerManager;
    private int defaultHeightPx;
    private boolean appOpenBridgeActive;
    private boolean lifecycleBound;
    private static boolean initialColdStartDone = false;

    private final BannerManager.HostCallback hostCallback = new BannerManager.HostCallback() {
        @Override
        public void onBannerLoaded() {
            if (appOpenBridgeActive || (bannerManager != null && bannerManager.isAppOpenLocked())) {
                return;
            }
            Activity activity = getActivity(getContext());
            if (activity != null) {
                applyDynamicHeight(activity);
            }
            showBanner();
        }

        @Override
        public void onBannerFailed() {
            hideAll();
        }

        @Override
        public void onBannerHidden() {
            hideAll();
        }

        @Override
        public void onBannerPending() {
            if (isAdsRemovedOrDisabled()) {
                hideAll();
                return;
            }
            showLoadingState();
        }
    };

    public SmartBannerView(@NonNull Context context) {
        super(context);
        init(context);
    }

    public SmartBannerView(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    public SmartBannerView(@NonNull Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(context);
    }

    private void init(@NonNull Context context) {
        setBackgroundColor(Color.TRANSPARENT);

        defaultHeightPx = dpToPx(context, 60);

        // 1. Built-in Native Shimmer Skeleton View (Zero 3rd party dependencies, flat hierarchy)
        shimmerSkeletonView = new ShimmerSkeletonView(context);
        addView(shimmerSkeletonView, new LayoutParams(LayoutParams.MATCH_PARENT, defaultHeightPx));

        // 2. Ad container
        adContainer = new LinearLayout(context);
        adContainer.setOrientation(LinearLayout.VERTICAL);
        adContainer.setVisibility(INVISIBLE);
        addView(adContainer, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        if (isInEditMode()) {
            return;
        }

        // 3. Bind lifecycle
        bindLifecycle(context);

        if (AdsSdk.isInitialized()) {
            bannerManager = AdsSdk.getInstance().banner();
        }

        NetworkStateMonitor.init(context);

        if (isAdsRemovedOrDisabled() || !NetworkStateMonitor.isOnline()) {
            hideAll();
            return;
        }

        setVisibility(VISIBLE);
        if (bannerManager != null && bannerManager.isBannerLoaded()) {
            if (adContainer != null) {
                adContainer.setVisibility(VISIBLE);
            }
            if (shimmerSkeletonView != null) {
                shimmerSkeletonView.setVisibility(GONE);
            }
        } else {
            showLoadingState();
        }
    }

    private void bindLifecycle(@NonNull Context context) {
        if (lifecycleBound) {
            return;
        }
        Activity activity = getActivity(context);
        if (activity instanceof LifecycleOwner) {
            ((LifecycleOwner) activity).getLifecycle().addObserver(this);
            lifecycleBound = true;
        }
    }

    private void unbindLifecycle(@NonNull Context context) {
        if (!lifecycleBound) {
            return;
        }
        Activity activity = getActivity(context);
        if (activity instanceof LifecycleOwner) {
            ((LifecycleOwner) activity).getLifecycle().removeObserver(this);
        }
        lifecycleBound = false;
    }

    public void setSkeletonDrawable(@NonNull Drawable drawable) {
        if (shimmerSkeletonView != null) {
            shimmerSkeletonView.setCustomDrawable(drawable);
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (isInEditMode()) {
            return;
        }
        bindLifecycle(getContext());
        if (isAdsRemovedOrDisabled()) {
            hideAll();
            return;
        }
        Activity activity = getActivity(getContext());
        if (activity != null) {
            applyDynamicHeightIfSdkReady(activity);
        }
        if (shimmerSkeletonView != null && shimmerSkeletonView.getVisibility() == VISIBLE) {
            shimmerSkeletonView.startShimmer();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (isInEditMode()) {
            return;
        }
        mainHandler.removeCallbacksAndMessages(null);
        if (shimmerSkeletonView != null) {
            shimmerSkeletonView.stopShimmer();
        }
        if (bannerManager != null) {
            bannerManager.detachHost(adContainer);
        }
        unbindLifecycle(getContext());
    }

    @Override
    public void onResume(@NonNull LifecycleOwner owner) {
        if (isAdsRemovedOrDisabled() || !NetworkStateMonitor.isOnline()) {
            hideAll();
            return;
        }

        Activity activity = getActivity(getContext());
        if (activity == null) {
            return;
        }

        if (bannerManager == null && AdsSdk.isInitialized()) {
            bannerManager = AdsSdk.getInstance().banner();
        }

        if (bannerManager == null) {
            hideAll();
            return;
        }

        if (!LifecycleGuard.isActivityValid(activity)) {
            hideAll();
            return;
        }

        if (bannerManager.isAppOpenLocked()) {
            appOpenBridgeActive = true;
            showHiddenBridge();
            return;
        }

        appOpenBridgeActive = false;
        mainHandler.removeCallbacksAndMessages(APP_OPEN_BRIDGE_TOKEN);
        applyDynamicHeightIfSdkReady(activity);

        if (bannerManager.isBannerLoaded()) {
            attachOrLoadNow();
            return;
        }

        if (shimmerSkeletonView != null && shimmerSkeletonView.getVisibility() == VISIBLE) {
            shimmerSkeletonView.startShimmer();
        }

        scheduleAttachOrLoad();
    }

    @Override
    public void onPause(@NonNull LifecycleOwner owner) {
        mainHandler.removeCallbacksAndMessages(LOAD_TOKEN);
        mainHandler.removeCallbacksAndMessages(APP_OPEN_BRIDGE_TOKEN);
        if (shimmerSkeletonView != null) {
            shimmerSkeletonView.stopShimmer();
        }
        if (bannerManager != null) {
            bannerManager.detachHost(adContainer);
        }
    }

    @Override
    public void onDestroy(@NonNull LifecycleOwner owner) {
        owner.getLifecycle().removeObserver(this);
        lifecycleBound = false;
        mainHandler.removeCallbacksAndMessages(null);
        if (bannerManager != null) {
            bannerManager.detachHost(adContainer);
        }
        if (shimmerSkeletonView != null) {
            shimmerSkeletonView.stopShimmer();
            shimmerSkeletonView = null;
        }
        adContainer = null;
    }

    public void onOpenAdShowing() {
        appOpenBridgeActive = false;
        if (bannerManager != null) {
            bannerManager.onAppOpenShowing();
        }
        showHiddenBridge();
    }

    public void onOpenAdDismissed() {
        if (bannerManager != null) {
            bannerManager.onAppOpenDismissed();
        }

        appOpenBridgeActive = true;
        mainHandler.removeCallbacksAndMessages(APP_OPEN_BRIDGE_TOKEN);
        showLoadingState();
        mainHandler.postDelayed(() -> {
            appOpenBridgeActive = false;
            Activity activity = getActivity(getContext());
            if (activity == null || !LifecycleGuard.isActivityValid(activity)) {
                hideAll();
                return;
            }

            if (bannerManager != null && bannerManager.isBannerLoaded()) {
                attachOrLoadNow();
                return;
            }

            scheduleAttachOrLoad();
        }, APP_OPEN_BRIDGE_TOKEN, 1000L);
    }

    private void scheduleAttachOrLoad() {
        boolean sdkAlreadyReady = AdsSdk.isInitialized() && AdsSdk.getInstance().sdk().isReady();
        long delayMs = (!initialColdStartDone && !sdkAlreadyReady) ? 2000L : 300L;
        initialColdStartDone = true;
        scheduleAttachOrLoad(delayMs);
    }

    private void scheduleAttachOrLoad(long delayMs) {
        if (isAdsRemovedOrDisabled()) {
            hideAll();
            return;
        }
        mainHandler.removeCallbacksAndMessages(LOAD_TOKEN);
        mainHandler.postDelayed(() -> {
            if (isAdsRemovedOrDisabled()) {
                hideAll();
                return;
            }
            Activity currentActivity = getActivity(getContext());
            if (currentActivity == null || !LifecycleGuard.isActivityValid(currentActivity)) {
                hideAll();
                return;
            }
            attachOrLoadNow();
        }, LOAD_TOKEN, delayMs);
    }

    private void attachOrLoadNow() {
        if (isAdsRemovedOrDisabled() || !NetworkStateMonitor.isOnline()) {
            hideAll();
            return;
        }

        if (adContainer == null || bannerManager == null) {
            return;
        }

        Activity currentActivity = getActivity(getContext());
        if (currentActivity == null || !LifecycleGuard.isActivityValid(currentActivity)) {
            hideAll();
            return;
        }

        applyDynamicHeightIfSdkReady(currentActivity);
        bannerManager.attachOrLoad(currentActivity, adContainer, hostCallback);
    }

    private void applyDynamicHeightIfSdkReady(@NonNull Activity activity) {
        if (bannerManager == null) {
            return;
        }
        if (bannerManager.isBannerLoaded() || (AdsSdk.isInitialized() && AdsSdk.getInstance().sdk().isReady())) {
            applyDynamicHeight(activity);
        }
    }

    private void applyDynamicHeight(@NonNull Activity activity) {
        if (bannerManager == null) {
            return;
        }

        int heightPx = bannerManager.getBannerHeightPx(activity);
        if (heightPx <= 0) {
            return;
        }

        ViewGroup.LayoutParams layoutParams = getLayoutParams();
        if (layoutParams != null && layoutParams.height != heightPx) {
            layoutParams.height = heightPx;
            setLayoutParams(layoutParams);
        }

        if (shimmerSkeletonView != null && shimmerSkeletonView.getLayoutParams() != null) {
            ViewGroup.LayoutParams shimmerLayoutParams = shimmerSkeletonView.getLayoutParams();
            if (shimmerLayoutParams.height != heightPx) {
                shimmerLayoutParams.height = heightPx;
                shimmerSkeletonView.setLayoutParams(shimmerLayoutParams);
            }
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int heightMode = MeasureSpec.getMode(heightMeasureSpec);

        if (heightMode == MeasureSpec.AT_MOST || heightMode == MeasureSpec.UNSPECIFIED || isInEditMode()) {
            heightMeasureSpec = MeasureSpec.makeMeasureSpec(defaultHeightPx, MeasureSpec.EXACTLY);
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }

    @Override
    protected void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        Activity activity = getActivity(getContext());
        if (activity != null) {
            applyDynamicHeightIfSdkReady(activity);
        }
    }

    public void showLoadingState() {
        if (isAdsRemovedOrDisabled() || !NetworkStateMonitor.isOnline()) {
            hideAll();
            return;
        }
        setVisibility(VISIBLE);
        if (adContainer != null) {
            adContainer.setVisibility(INVISIBLE);
        }
        if (shimmerSkeletonView != null) {
            shimmerSkeletonView.setVisibility(VISIBLE);
            shimmerSkeletonView.startShimmer();
        }
    }

    private void showHiddenBridge() {
        setVisibility(INVISIBLE);
        if (adContainer != null) {
            adContainer.setVisibility(INVISIBLE);
        }
        if (shimmerSkeletonView != null) {
            shimmerSkeletonView.stopShimmer();
            shimmerSkeletonView.setVisibility(INVISIBLE);
        }
    }

    public void showBanner() {
        setVisibility(VISIBLE);
        if (shimmerSkeletonView != null) {
            shimmerSkeletonView.stopShimmer();
            shimmerSkeletonView.setVisibility(GONE);
        }
        if (adContainer != null) {
            adContainer.setVisibility(VISIBLE);
        }
    }

    public void hideAll() {
        setVisibility(GONE);
        if (adContainer != null) {
            adContainer.setVisibility(GONE);
        }
        if (shimmerSkeletonView != null) {
            shimmerSkeletonView.stopShimmer();
            shimmerSkeletonView.setVisibility(GONE);
        }
    }

    private boolean isAdsRemovedOrDisabled() {
        if (!AdsSdk.isInitialized()) {
            return false;
        }
        AdsConfig cfg = AdsSdk.getInstance().getConfig();
        return cfg.isAdsRemoved() || !cfg.isBannerEnabled() || cfg.getBannerId() == null || cfg.getBannerId().isEmpty();
    }

    @Nullable
    private Activity getActivity(@Nullable Context context) {
        while (context instanceof ContextWrapper) {
            if (context instanceof Activity) {
                return (Activity) context;
            }
            context = ((ContextWrapper) context).getBaseContext();
        }
        return null;
    }

    private static int dpToPx(@NonNull Context context, int dp) {
        return (int) (dp * context.getResources().getDisplayMetrics().density + 0.5f);
    }
}
