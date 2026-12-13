package com.smdey.ads.sdk.nativead;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.TypedArray;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.FrameLayout;

import androidx.annotation.LayoutRes;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;

import com.google.android.libraries.ads.mobile.sdk.common.LoadAdError;
import com.google.android.libraries.ads.mobile.sdk.nativead.NativeAd;
import com.google.android.libraries.ads.mobile.sdk.nativead.NativeAdView;
import com.smdey.ads.sdk.AdsConfig;
import com.smdey.ads.sdk.AdsSdk;
import com.smdey.ads.sdk.R;
import com.smdey.ads.sdk.banner.ShimmerSkeletonView;
import com.smdey.ads.sdk.core.LifecycleGuard;
import com.smdey.ads.sdk.core.NetworkStateMonitor;

import java.lang.ref.WeakReference;

public final class SmartNativeAdView extends FrameLayout implements DefaultLifecycleObserver {

    private ShimmerSkeletonView skeletonView;
    private NativeAd currentNativeAd;
    private NativeAdView currentNativeAdView;
    private View currentRootView;
    private int adLayoutResId = 0;
    private boolean isAttachedToLifecycle = false;
    private int loadGeneration = 0;

    public SmartNativeAdView(@NonNull Context context) {
        this(context, null);
    }

    public SmartNativeAdView(@NonNull Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public SmartNativeAdView(@NonNull Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(context, attrs);
    }

    private void init(@NonNull Context context, @Nullable AttributeSet attrs) {
        int defaultHeight = (int) (70 * context.getResources().getDisplayMetrics().density + 0.5f);
        int skeletonHeightPx = defaultHeight;
        if (attrs != null) {
            TypedArray a = context.obtainStyledAttributes(attrs, R.styleable.SmartNativeAdView);
            adLayoutResId = a.getResourceId(R.styleable.SmartNativeAdView_ad_layout, 0);
            skeletonHeightPx = a.getDimensionPixelSize(R.styleable.SmartNativeAdView_ad_skeleton_height, defaultHeight);
            a.recycle();
        }

        // 1. Create native hardware-accelerated GPU pulse skeleton
        skeletonView = new ShimmerSkeletonView(context);
        addView(skeletonView, new LayoutParams(LayoutParams.MATCH_PARENT, skeletonHeightPx));

        if (isInEditMode()) {
            return;
        }

        // 2. Bind to Activity lifecycle
        bindLifecycle(context);

        // 3. Auto-load if ad_layout was specified in XML
        if (adLayoutResId != 0) {
            post(this::loadAd);
        }
    }

    private void bindLifecycle(Context context) {
        if (isAttachedToLifecycle) {
            return;
        }
        Activity activity = getActivity(context);
        if (activity instanceof LifecycleOwner) {
            ((LifecycleOwner) activity).getLifecycle().addObserver(this);
            isAttachedToLifecycle = true;
        }
    }

    private void unbindLifecycle(Context context) {
        if (!isAttachedToLifecycle) {
            return;
        }
        Activity activity = getActivity(context);
        if (activity instanceof LifecycleOwner) {
            ((LifecycleOwner) activity).getLifecycle().removeObserver(this);
        }
        isAttachedToLifecycle = false;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!isInEditMode()) {
            bindLifecycle(getContext());
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (isInEditMode()) {
            return;
        }
        loadGeneration++;
        destroyCurrentAd();
        if (currentRootView != null) {
            removeView(currentRootView);
            currentRootView = null;
        }
        if (skeletonView != null) {
            skeletonView.stopShimmer();
        }
        unbindLifecycle(getContext());
    }

    public void loadAd() {
        if (adLayoutResId != 0) {
            loadAd(adLayoutResId);
        }
    }

    public void loadAd(@LayoutRes int layoutResId) {
        this.adLayoutResId = layoutResId;

        if (!AdsSdk.isInitialized()) {
            return;
        }

        AdsConfig cfg = AdsSdk.getInstance().getConfig();
        if (cfg.isAdsRemoved() || !cfg.isNativeEnabled()
                || cfg.getNativeId() == null || cfg.getNativeId().trim().isEmpty()
                || !NetworkStateMonitor.isOnline()) {
            hideAll();
            return;
        }

        Activity activity = getActivity(getContext());
        if (!LifecycleGuard.isActivityValid(activity)) {
            hideAll();
            return;
        }

        // Show pulse skeleton while loading
        if (currentRootView != null) {
            currentRootView.setVisibility(GONE);
        }
        setVisibility(VISIBLE);
        if (skeletonView != null) {
            skeletonView.setVisibility(VISIBLE);
            skeletonView.startShimmer();
        }

        final int requestGen = ++loadGeneration;
        AdsSdk.getInstance().nativeAd().load(activity, new NativeLoadCallback(this, activity, requestGen));
    }

    private void onLoadSucceeded(@NonNull NativeAd nativeAd, int requestGen) {
        if (requestGen != loadGeneration || !isAttachedToWindow()) {
            nativeAd.destroy();
            return;
        }
        displayAd(nativeAd);
    }

    private void onLoadFailed(int requestGen) {
        if (requestGen != loadGeneration) {
            return;
        }
        if (skeletonView != null) {
            skeletonView.stopShimmer();
            skeletonView.setVisibility(GONE);
        }
        if (currentNativeAd != null && currentRootView != null) {
            currentRootView.setVisibility(VISIBLE);
            setVisibility(VISIBLE);
        } else {
            hideAll();
        }
    }

    private void displayAd(@NonNull NativeAd nativeAd) {
        if (adLayoutResId == 0) {
            nativeAd.destroy();
            hideAll();
            return;
        }

        // 1. Prevent memory leaks: destroy previous ad
        destroyCurrentAd();

        // 2. Remove previous ad view from layout
        if (currentRootView != null) {
            removeView(currentRootView);
            currentRootView = null;
        }

        // 3. Inflate host app's XML template
        View inflated = LayoutInflater.from(getContext()).inflate(adLayoutResId, this, false);

        NativeAdView nativeAdView;
        if (inflated instanceof NativeAdView) {
            nativeAdView = (NativeAdView) inflated;
        } else {
            nativeAdView = findChildNativeAdView(inflated);
        }

        if (nativeAdView == null) {
            nativeAd.destroy();
            hideAll();
            return;
        }

        currentNativeAd = nativeAd;
        NativeAdBinder.bind(nativeAdView, nativeAd);
        currentNativeAdView = nativeAdView;

        currentRootView = inflated;
        addView(currentRootView);

        // 4. Reveal ad and hide skeleton
        if (skeletonView != null) {
            skeletonView.stopShimmer();
            skeletonView.setVisibility(GONE);
        }
        currentRootView.setVisibility(VISIBLE);
        setVisibility(VISIBLE);
    }

    private NativeAdView findChildNativeAdView(View root) {
        View v = NativeAdBinder.findView(root, getContext(), "nativeAdView");
        if (v instanceof NativeAdView) {
            return (NativeAdView) v;
        }
        return null;
    }

    public void hideAll() {
        if (skeletonView != null) {
            skeletonView.stopShimmer();
            skeletonView.setVisibility(GONE);
        }
        if (currentRootView != null) {
            currentRootView.setVisibility(GONE);
        }
        setVisibility(GONE);
    }

    private void destroyCurrentAd() {
        if (currentNativeAdView != null) {
            currentNativeAdView.destroy();
            currentNativeAdView = null;
        }
        if (currentNativeAd != null) {
            currentNativeAd.destroy();
            currentNativeAd = null;
        }
    }

    @Override
    public void onResume(@NonNull LifecycleOwner owner) {
        if (AdsSdk.isInitialized()) {
            AdsConfig cfg = AdsSdk.getInstance().getConfig();
            if (cfg.isAdsRemoved() || !cfg.isNativeEnabled()) {
                loadGeneration++;
                destroyCurrentAd();
                if (currentRootView != null) {
                    removeView(currentRootView);
                    currentRootView = null;
                }
                hideAll();
                return;
            }
        }
        if (skeletonView != null && skeletonView.getVisibility() == VISIBLE && currentNativeAd == null) {
            skeletonView.startShimmer();
        }
    }

    @Override
    public void onPause(@NonNull LifecycleOwner owner) {
        if (skeletonView != null) {
            skeletonView.stopShimmer();
        }
    }

    @Override
    public void onDestroy(@NonNull LifecycleOwner owner) {
        loadGeneration++;
        destroyCurrentAd();
        if (skeletonView != null) {
            skeletonView.stopShimmer();
        }
        owner.getLifecycle().removeObserver(this);
        isAttachedToLifecycle = false;
    }

    private static final class NativeLoadCallback implements NativeAdManager.OnNativeAdLoadedListener {
        private final WeakReference<SmartNativeAdView> viewRef;
        private final WeakReference<Activity> activityRef;
        private final int requestGen;

        NativeLoadCallback(@NonNull SmartNativeAdView view, @NonNull Activity activity, int requestGen) {
            this.viewRef = new WeakReference<>(view);
            this.activityRef = new WeakReference<>(activity);
            this.requestGen = requestGen;
        }

        @Override
        public void onAdLoaded(@NonNull NativeAd nativeAd) {
            SmartNativeAdView view = viewRef.get();
            Activity currentActivity = activityRef.get();
            if (view == null || !LifecycleGuard.isActivityValid(currentActivity)) {
                nativeAd.destroy();
                return;
            }
            view.onLoadSucceeded(nativeAd, requestGen);
        }

        @Override
        public void onAdFailedToLoad(@Nullable LoadAdError error) {
            SmartNativeAdView view = viewRef.get();
            Activity currentActivity = activityRef.get();
            if (view == null || !LifecycleGuard.isActivityValid(currentActivity)) {
                return;
            }
            view.onLoadFailed(requestGen);
        }
    }

    private static Activity getActivity(Context context) {
        while (context instanceof ContextWrapper) {
            if (context instanceof Activity) {
                return (Activity) context;
            }
            context = ((ContextWrapper) context).getBaseContext();
        }
        return null;
    }
}
