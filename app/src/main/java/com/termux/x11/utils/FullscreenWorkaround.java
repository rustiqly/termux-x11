package com.termux.x11.utils;

import static android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN;
import static android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE;
import static android.view.WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST;

import android.app.Activity;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsAnimationCompat;
import androidx.core.view.WindowInsetsCompat;

import com.termux.x11.MainActivity;
import com.termux.x11.Prefs;
import com.termux.x11.R;

import java.util.List;

/**
 * Keeps the X surface container clear of the soft keyboard, triggering the resize at the
 * <em>start</em> of the IME inset animation and coalescing animation-start / settled-end / rapid
 * retarget bursts into one X-root resize per keyboard toggle.
 *
 * <p>Background (https://issuetracker.google.com/issues/36911528): a fullscreen immersive window
 * ({@code FLAG_FULLSCREEN}, {@code fitsSystemWindows=false}) is not reliably resized by the
 * platform even under {@code SOFT_INPUT_ADJUST_RESIZE}. Previously this class listened only to
 * {@code OnGlobalLayoutListener} + {@code getWindowVisibleDisplayFrame}, which did not report the
 * new height until Android's ~250-300 ms IME animation finished — leaving the guest monitor refit
 * and shell relayout to run serially after the keyboard had already stopped moving.
 *
 * <p>Now it registers a {@link WindowInsetsAnimationCompat.Callback} paired with
 * {@link ViewCompat#setOnApplyWindowInsetsListener} on the root content view (the parent of
 * {@code LorieView} and the extra-keys bar):
 *
 * <ul>
 *   <li>At animation start ({@code onPrepare} -> end-state {@code onApplyWindowInsets} ->
 *       {@code onStart}), the cold/start resize jumps immediately to the animation's final IME
 *       inset so {@code LorieView} re-measures and sends {@code sendWindowChange} in frame 0.
 *   <li>Per-frame {@code onProgress} ticks are ignored so the X root is never spammed mid-slide.
 *   <li>At {@code onEnd} (or mid-flight retargets), differences within
 *       {@link ImeResizePolicy#IME_RESIZE_TOLERANCE_PX} are absorbed without resizing, and real
 *       changes arriving within {@link ImeResizePolicy#IME_RESIZE_SETTLE_MS} of the previous resize
 *       are deferred on the main handler so rapid bursts coalesce to the latest value.
 *   <li>If an OEM does not animate (or never dispatches {@code Type.ime()} insets), settled
 *       {@code OnApplyWindowInsets} and the historical {@code OnGlobalLayoutListener} visible-frame
 *       check stay wired as fail-open fallbacks.
 * </ul>
 */
public class FullscreenWorkaround {
    private static final String LOG_TAG = "Phoshdroid";

    public static FullscreenWorkaround assistActivity(Activity activity) {
        return new FullscreenWorkaround(activity);
    }

    private final Activity mActivity;
    @Nullable
    private final FrameLayout mRootContent;
    private final ImeResizePolicy.Tracker mTracker = new ImeResizePolicy.Tracker();
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Runnable mPendingSettleRunnable = this::onSettleTimeout;
    @Nullable
    private WindowInsetsCompat mLastInsets;
    private boolean mDestroyed = false;

    private FullscreenWorkaround(Activity activity) {
        mActivity = activity;
        FrameLayout contentContainer = activity.findViewById(android.R.id.content);
        View child = contentContainer != null ? contentContainer.getChildAt(0) : null;
        mRootContent = (child instanceof FrameLayout) ? (FrameLayout) child : null;
        if (mRootContent == null) {
            return;
        }

        mRootContent.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(@NonNull View v) {
            }

            @Override
            public void onViewDetachedFromWindow(@NonNull View v) {
                mHandler.removeCallbacks(mPendingSettleRunnable);
            }
        });

        // Legacy settled-inset fallback for OEMs that neither animate nor deliver Type.ime() insets.
        contentContainer.getViewTreeObserver().addOnGlobalLayoutListener(this::possiblyResizeChildOfContent);

        ViewCompat.setOnApplyWindowInsetsListener(mRootContent, (view, insets) -> {
            mLastInsets = insets;
            WindowInsetsCompat rootInsets = ViewCompat.getRootWindowInsets(view);
            boolean imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime());
            int dispatchedImeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom;
            int rootImeBottom = rootInsets != null
                    ? rootInsets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                    : dispatchedImeBottom;
            ImeResizePolicy.Decision decision = mTracker.onApplyWindowInsets(
                    resizeAllowedForInsets(),
                    imeVisible,
                    dispatchedImeBottom,
                    rootImeBottom,
                    containerHeight(),
                    SystemClock.uptimeMillis());
            handleDecision(decision, insets, true);
            return insets;
        });

        // Fail open if a stripped/quirky runtime refuses the animation callback registration:
        // OnApplyWindowInsetsListener and OnGlobalLayoutListener above remain live.
        try {
            ViewCompat.setWindowInsetsAnimationCallback(
                    mRootContent,
                    new WindowInsetsAnimationCompat.Callback(
                            WindowInsetsAnimationCompat.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                        @Override
                        public void onPrepare(@NonNull WindowInsetsAnimationCompat animation) {
                            if (!ImeResizePolicy.isImeAnimation(
                                    animation.getTypeMask(), WindowInsetsCompat.Type.ime())) {
                                return;
                            }
                            mTracker.onAnimationPrepare(SystemClock.uptimeMillis());
                        }

                        @NonNull
                        @Override
                        public WindowInsetsAnimationCompat.BoundsCompat onStart(
                                @NonNull WindowInsetsAnimationCompat animation,
                                @NonNull WindowInsetsAnimationCompat.BoundsCompat bounds) {
                            if (!ImeResizePolicy.isImeAnimation(
                                    animation.getTypeMask(), WindowInsetsCompat.Type.ime())) {
                                return bounds;
                            }
                            WindowInsetsCompat rootInsets = ViewCompat.getRootWindowInsets(mRootContent);
                            boolean hasRoot = rootInsets != null;
                            boolean rootImeVisible = hasRoot && rootInsets.isVisible(WindowInsetsCompat.Type.ime());
                            int rootImeBottom = hasRoot
                                    ? rootInsets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                                    : 0;
                            ImeResizePolicy.Decision decision = mTracker.onAnimationStart(
                                    resizeAllowedForInsets(),
                                    bounds.getLowerBound().bottom,
                                    bounds.getUpperBound().bottom,
                                    hasRoot,
                                    rootImeVisible,
                                    rootImeBottom,
                                    computeAncestorBottomInset(),
                                    containerHeight(),
                                    SystemClock.uptimeMillis());
                            handleDecision(decision, mLastInsets, true);
                            return bounds;
                        }

                        @NonNull
                        @Override
                        public WindowInsetsCompat onProgress(
                                @NonNull WindowInsetsCompat insets,
                                @NonNull List<WindowInsetsAnimationCompat> runningAnimations) {
                            // Keep the animation-start target locked; never spam X root resizes per frame.
                            mTracker.onAnimationProgress();
                            return insets;
                        }

                        @Override
                        public void onEnd(@NonNull WindowInsetsAnimationCompat animation) {
                            if (!ImeResizePolicy.isImeAnimation(
                                    animation.getTypeMask(), WindowInsetsCompat.Type.ime())) {
                                return;
                            }
                            WindowInsetsCompat rootInsets = ViewCompat.getRootWindowInsets(mRootContent);
                            boolean hasRoot = rootInsets != null;
                            boolean rootImeVisible = hasRoot && rootInsets.isVisible(WindowInsetsCompat.Type.ime());
                            int rootImeBottom = hasRoot
                                    ? rootInsets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                                    : 0;
                            ImeResizePolicy.Decision decision = mTracker.onAnimationEnd(
                                    resizeAllowedForInsets(),
                                    hasRoot,
                                    rootImeVisible,
                                    rootImeBottom,
                                    computeAncestorBottomInset(),
                                    containerHeight(),
                                    SystemClock.uptimeMillis());
                            handleDecision(decision, mLastInsets, true);
                        }
                    });
        } catch (Throwable t) {
            Log.w(LOG_TAG, "ime-resize: animation callback unavailable, using settled-inset fallback", t);
        }

        ViewCompat.requestApplyInsets(mRootContent);
    }

    /**
     * Clears transient animation and settle bookkeeping across rotation, fold/unfold or display
     * moves so a dropped {@code onEnd} or pending portrait resize can never wedge later inset
     * updates.
     */
    public void onConfigurationChanged() {
        mHandler.removeCallbacks(mPendingSettleRunnable);
        mTracker.onConfigurationChanged();
        if (mRootContent != null) {
            ViewCompat.requestApplyInsets(mRootContent);
        }
    }

    /** Cancels any pending deferred settle callback when the hosting activity is destroyed. */
    public void onDestroy() {
        mDestroyed = true;
        mHandler.removeCallbacks(mPendingSettleRunnable);
    }

    private void onSettleTimeout() {
        if (mDestroyed || mRootContent == null || mActivity.isFinishing() || mActivity.isDestroyed()) {
            return;
        }
        ImeResizePolicy.Decision decision = mTracker.onSettleTimeout(SystemClock.uptimeMillis());
        handleDecision(decision, mLastInsets, true);
    }

    private void possiblyResizeChildOfContent() {
        if (mRootContent == null) {
            return;
        }
        boolean resizeAllowed = resizeAllowedForInsets();
        if (!resizeAllowed) {
            ImeResizePolicy.Decision decision = mTracker.onLegacyGlobalLayout(
                    false, false, 0, 0, containerHeight(), SystemClock.uptimeMillis());
            handleDecision(decision, mLastInsets, false);
            return;
        }
        if (mTracker.isAnimating() || mTracker.hasObservedImeInsets()) {
            return;
        }
        Prefs p = MainActivity.getPrefs();
        boolean flagFullscreen =
                (mActivity.getWindow().getAttributes().flags & FLAG_FULLSCREEN) == FLAG_FULLSCREEN;
        boolean legacyAllowed = ImeResizePolicy.shouldUseLegacyFallback(
                resizesForKeyboard(),
                p == null || p.Reseed.get(),
                SamsungDexUtils.checkDeXEnabled(mActivity),
                p != null && p.fullscreen.get(),
                flagFullscreen,
                mActivity.hasWindowFocus());
        int rootHeight = mRootContent.getRootView().getHeight();
        int usableHeightNow = computeUsableHeight(mRootContent);
        ImeResizePolicy.Decision decision = mTracker.onLegacyGlobalLayout(
                true,
                legacyAllowed,
                rootHeight,
                usableHeightNow,
                containerHeight(),
                SystemClock.uptimeMillis());
        // Avoid flooding logcat on idle 0->0 global layout ticks before Type.ime() is observed.
        boolean logIgnored = decision.candidateBottom != 0 || decision.bottomInset != 0;
        handleDecision(decision, mLastInsets, logIgnored);
    }

    private void handleDecision(
            ImeResizePolicy.Decision decision,
            @Nullable WindowInsetsCompat insets,
            boolean logIgnored) {
        if (mRootContent == null) {
            return;
        }
        if (decision.cancelPending) {
            mHandler.removeCallbacks(mPendingSettleRunnable);
        }
        switch (decision.action) {
            case APPLY: {
                mHandler.removeCallbacks(mPendingSettleRunnable);
                applyPadding(decision, insets);
                break;
            }
            case DEFER: {
                if (logIgnored) {
                    ImeResizePolicy.ScreenSize candidateSize =
                            resolveXRootForBottom(decision.candidateBottom, insets);
                    Log.i(LOG_TAG, decision.formatLogLine(candidateSize));
                }
                mHandler.removeCallbacks(mPendingSettleRunnable);
                mHandler.postDelayed(mPendingSettleRunnable, Math.max(1L, decision.deferDelayMs));
                break;
            }
            case IGNORE: {
                if (logIgnored) {
                    ImeResizePolicy.ScreenSize candidateSize =
                            resolveXRootForBottom(decision.candidateBottom, insets);
                    Log.i(LOG_TAG, decision.formatLogLine(candidateSize));
                }
                syncSystemBarPaddingOnly(decision.bottomInset, insets);
                break;
            }
        }
    }

    /**
     * Applies the resolved bottom inset as bottom padding on {@link #mRootContent} and emits
     * exactly one structured {@code ime-resize:} log line per applied X-root resize.
     *
     * <p>Using bottom padding instead of shrinking {@code LayoutParams.height} keeps
     * {@code mRootContent} {@code MATCH_PARENT} across rotations/display moves and keeps its solid
     * black background covering the area behind the rising IME (preventing a light-theme flash),
     * while shrinking {@code R.id.frame} / {@code LorieView} and keeping the bottom-anchored
     * extra-keys bar and summon button seated directly above the keyboard.
     */
    private void applyPadding(ImeResizePolicy.Decision decision, @Nullable WindowInsetsCompat insets) {
        if (mRootContent == null) {
            return;
        }
        int[] padding = resolvePadding(decision.bottomInset, insets);
        int left = padding[0];
        int top = padding[1];
        int right = padding[2];
        int bottom = padding[3];
        ImeResizePolicy.ScreenSize xRoot = resolveXRootForPadding(left, top, right, bottom);
        if (mRootContent.getPaddingLeft() == left
                && mRootContent.getPaddingTop() == top
                && mRootContent.getPaddingRight() == right
                && mRootContent.getPaddingBottom() == bottom) {
            Log.i(LOG_TAG, "ime-resize: ignored " + xRoot.width + "x" + xRoot.height
                    + " src=" + decision.source.label
                    + " delta=" + decision.deltaPx
                    + " t=" + decision.elapsedSinceAnimStartMs
                    + " reason=padding-unchanged");
            return;
        }
        Log.i(LOG_TAG, decision.formatLogLine(xRoot));
        mRootContent.setPadding(left, top, right, bottom);
    }

    private void syncSystemBarPaddingOnly(int bottomInset, @Nullable WindowInsetsCompat insets) {
        if (mRootContent == null) {
            return;
        }
        int[] padding = resolvePadding(bottomInset, insets);
        int left = padding[0];
        int top = padding[1];
        int right = padding[2];
        int bottom = padding[3];
        if (mRootContent.getPaddingLeft() == left
                && mRootContent.getPaddingTop() == top
                && mRootContent.getPaddingRight() == right
                && mRootContent.getPaddingBottom() == bottom) {
            return;
        }
        mRootContent.setPadding(left, top, right, bottom);
    }

    private int[] resolvePadding(int bottomInset, @Nullable WindowInsetsCompat insets) {
        Prefs p = MainActivity.getPrefs();
        boolean fullscreen = p == null || p.fullscreen.get();
        int left = 0;
        int top = 0;
        int right = 0;
        int bottom = Math.max(0, bottomInset);
        if (!fullscreen && insets != null) {
            Insets sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            left = sysBars.left;
            top = sysBars.top;
            right = sysBars.right;
            bottom = Math.max(sysBars.bottom, bottom);
        }
        return new int[] { left, top, right, bottom };
    }

    private ImeResizePolicy.ScreenSize resolveXRootForBottom(int bottomInset, @Nullable WindowInsetsCompat insets) {
        int[] padding = resolvePadding(bottomInset, insets);
        return resolveXRootForPadding(padding[0], padding[1], padding[2], padding[3]);
    }

    private ImeResizePolicy.ScreenSize resolveXRootForPadding(int left, int top, int right, int bottom) {
        int surfaceW = Math.max(0, containerWidth() - left - right);
        int availableH = Math.max(0, containerHeight() - top - extraKeysBottomPadding());
        int surfaceH = ImeResizePolicy.targetSurfaceHeight(availableH, bottom);
        Prefs p = MainActivity.getPrefs();
        if (p == null) {
            return new ImeResizePolicy.ScreenSize(surfaceW, surfaceH);
        }
        return ImeResizePolicy.resolveScreenSize(
                surfaceW,
                surfaceH,
                p.displayResolutionMode.get(),
                p.displayScale.get(),
                p.displayResolutionExact.get(),
                p.displayResolutionCustom.get(),
                p.adjustResolution.get());
    }

    private boolean resizeAllowedForInsets() {
        Prefs p = MainActivity.getPrefs();
        return ImeResizePolicy.shouldResizeForInsets(
                resizesForKeyboard(),
                p == null || p.Reseed.get(),
                SamsungDexUtils.checkDeXEnabled(mActivity));
    }

    private int containerWidth() {
        if (mRootContent == null) {
            return 0;
        }
        int w = mRootContent.getWidth();
        if (w > 0) {
            return w;
        }
        if (mRootContent.getParent() instanceof View) {
            return Math.max(0, ((View) mRootContent.getParent()).getWidth());
        }
        return 0;
    }

    private int containerHeight() {
        if (mRootContent == null) {
            return 0;
        }
        int h = mRootContent.getHeight();
        if (h > 0) {
            return h;
        }
        if (mRootContent.getParent() instanceof View) {
            return Math.max(0, ((View) mRootContent.getParent()).getHeight());
        }
        return 0;
    }

    private int extraKeysBottomPadding() {
        if (mRootContent == null) {
            return 0;
        }
        View frame = mRootContent.findViewById(R.id.frame);
        return frame != null ? Math.max(0, frame.getPaddingBottom()) : 0;
    }

    /** Bottom pixels already consumed between {@code DecorView} and {@code android.R.id.content}. */
    private int computeAncestorBottomInset() {
        if (mRootContent == null) {
            return 0;
        }
        View rootView = mRootContent.getRootView();
        View parent = (mRootContent.getParent() instanceof View) ? (View) mRootContent.getParent() : null;
        if (rootView == null || parent == null) {
            return 0;
        }
        int rootHeight = rootView.getHeight();
        int parentHeight = parent.getHeight();
        if (rootHeight <= 0 || parentHeight <= 0) {
            return 0;
        }
        int[] loc = new int[2];
        parent.getLocationInWindow(loc);
        int parentBottom = loc[1] + parentHeight;
        return Math.max(0, rootHeight - parentBottom);
    }

    /**
     * phoshdroid: only a window that asks to be resized for the keyboard may be resized here.
     * MainActivity sets ADJUST_RESIZE, so the surface — and with it the X root, which
     * LorieView derives from its measured size — shrinks for the keyboard and the desktop
     * dodges it instead of hiding behind it. Under any other adjust mode this stays inert.
     */
    private boolean resizesForKeyboard() {
        int adjust = mActivity.getWindow().getAttributes().softInputMode & SOFT_INPUT_MASK_ADJUST;
        return adjust == SOFT_INPUT_ADJUST_RESIZE;
    }

    private int computeUsableHeight(View v) {
        Rect r = new Rect();
        v.getWindowVisibleDisplayFrame(r);
        return (r.bottom - r.top);
    }
}
