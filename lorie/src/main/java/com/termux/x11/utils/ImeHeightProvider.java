package com.termux.x11.utils;

import static android.os.Build.VERSION.SDK_INT;

import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.os.Build.VERSION_CODES;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.core.view.WindowInsetsAnimationCompat;
import java.util.List;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.PopupWindow;

import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.termux.x11.MainActivity;

public class ImeHeightProvider {
    // Reports the soft keyboard height so the activity window never has to resize for it.
    // WindowInsetsCompat.Type.ime() is only reliable since API 30; below that the height comes from
    // an invisible zero-width PopupWindow which declares ADJUST_RESIZE and is resized by the system
    // in the activity's stead. For the technique, see https://github.com/turnsk/keyboardheight

    private final MainActivity activity;
    private final FrameLayout content;
    private final ImeResizePolicy.Tracker tracker = new ImeResizePolicy.Tracker();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable settle = () -> handle(tracker.onSettleTimeout(SystemClock.uptimeMillis()));
    private boolean destroyed;

    private ImeHeightProvider(MainActivity activity) {
        this.activity = activity;
        content = activity.findViewById(android.R.id.content);
    }

    public static ImeHeightProvider assistActivity(MainActivity activity) {
        ImeHeightProvider provider = new ImeHeightProvider(activity);
        provider.install();
        return provider;
    }

    private boolean allowed() {
        return activity.hasWindowFocus() && !SamsungDexUtils.checkDeXEnabled(activity)
                && !activity.isInPictureInPictureMode();
    }

    private int navBottom(WindowInsetsCompat insets) {
        View child = content.getChildAt(0);
        return insets != null && child != null && child.getFitsSystemWindows()
                ? insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom : 0;
    }

    private void handle(ImeResizePolicy.Decision decision) {
        if (destroyed) return;
        if (decision.cancelPending) handler.removeCallbacks(settle);
        if (decision.action == ImeResizePolicy.Action.APPLY) {
            handler.removeCallbacks(settle);
            activity.setImeHeight(decision.bottomInset);
        } else if (decision.action == ImeResizePolicy.Action.DEFER) {
            handler.removeCallbacks(settle);
            handler.postDelayed(settle, Math.max(1L, decision.deferDelayMs));
        }
        Log.i("ImeHeightProvider", decision.formatLogLine(content.getWidth(),
                Math.max(0, content.getHeight() - decision.bottomInset)));
    }

    public void onConfigurationChanged() {
        handler.removeCallbacks(settle);
        tracker.onConfigurationChanged();
        ViewCompat.requestApplyInsets(activity.getWindow().getDecorView());
    }

    public void onDestroy() {
        destroyed = true;
        handler.removeCallbacks(settle);
    }

    private void install() {

        if (SDK_INT >= VERSION_CODES.R) {
            View decor = activity.getWindow().getDecorView();
            content.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) { onConfigurationChanged(); }
                @Override public void onViewDetachedFromWindow(View v) {
                    handler.removeCallbacks(settle);
                    tracker.onConfigurationChanged();
                }
            });
            ViewCompat.setOnApplyWindowInsetsListener(decor, (v, insets) -> {
                int raw = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom;
                handle(tracker.onApplyWindowInsets(allowed(),
                        insets.isVisible(WindowInsetsCompat.Type.ime()),
                        Math.max(0, raw - navBottom(insets)), raw, content.getHeight(),
                        SystemClock.uptimeMillis()));
                return ViewCompat.onApplyWindowInsets(v, insets);
            });
            ViewCompat.setWindowInsetsAnimationCallback(decor,
                    new WindowInsetsAnimationCompat.Callback(WindowInsetsAnimationCompat.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                private boolean ime(WindowInsetsAnimationCompat a) {
                    return ImeResizePolicy.isImeAnimation(a.getTypeMask(), WindowInsetsCompat.Type.ime());
                }
                @Override public void onPrepare(@NonNull WindowInsetsAnimationCompat a) {
                    if (ime(a)) tracker.onAnimationPrepare(SystemClock.uptimeMillis());
                }
                @NonNull @Override public WindowInsetsAnimationCompat.BoundsCompat onStart(
                        @NonNull WindowInsetsAnimationCompat a,
                        @NonNull WindowInsetsAnimationCompat.BoundsCompat bounds) {
                    if (ime(a)) {
                        WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(decor);
                        handle(tracker.onAnimationStart(allowed(), bounds.getLowerBound().bottom,
                                bounds.getUpperBound().bottom, insets != null,
                                insets != null && insets.isVisible(WindowInsetsCompat.Type.ime()),
                                insets == null ? 0 : insets.getInsets(WindowInsetsCompat.Type.ime()).bottom,
                                navBottom(insets), content.getHeight(), SystemClock.uptimeMillis()));
                    }
                    return bounds;
                }
                @NonNull @Override public WindowInsetsCompat onProgress(@NonNull WindowInsetsCompat insets,
                        @NonNull List<WindowInsetsAnimationCompat> running) {
                    tracker.onAnimationProgress();
                    return insets;
                }
                @Override public void onEnd(@NonNull WindowInsetsAnimationCompat a) {
                    if (!ime(a)) return;
                    WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(decor);
                    handle(tracker.onAnimationEnd(allowed(), insets != null,
                            insets != null && insets.isVisible(WindowInsetsCompat.Type.ime()),
                            insets == null ? 0 : insets.getInsets(WindowInsetsCompat.Type.ime()).bottom,
                            navBottom(insets), content.getHeight(), SystemClock.uptimeMillis()));
                }
            });
            ViewCompat.requestApplyInsets(decor);
            return;
        }

        View sensor = new View(activity);
        PopupWindow popup = new PopupWindow(sensor, 0, WindowManager.LayoutParams.MATCH_PARENT);
        popup.setBackgroundDrawable(new ColorDrawable(0));
        popup.setFocusable(false);
        popup.setTouchable(false);
        popup.setInputMethodMode(PopupWindow.INPUT_METHOD_NEEDED);
        popup.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);

        content.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {
                popup.showAtLocation(content, Gravity.NO_GRAVITY, 0, 0);
            }

            @Override public void onViewDetachedFromWindow(View v) {
                popup.dismiss();
            }
        });

        sensor.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            Rect visibleFrame = new Rect();
            sensor.getWindowVisibleDisplayFrame(visibleFrame);

            DisplayMetrics metrics = new DisplayMetrics();
            activity.getRealMetrics(metrics);

            report(activity, content, metrics.heightPixels - visibleFrame.bottom, ViewCompat.getRootWindowInsets(content));
        });
    }

    // Both sources measure from the bottom of the screen, so they include the navigation bar
    // whenever it is shown below the keyboard - that space is already handled by fitsSystemWindows.
    private static void report(MainActivity activity, FrameLayout content, int bottom, WindowInsetsCompat insets) {
        View child = content.getChildAt(0);
        int imeHeight = 0;
        if (activity.hasWindowFocus() && !SamsungDexUtils.checkDeXEnabled(activity) && !activity.isInPictureInPictureMode()) {
            int navBottom = (insets != null && child.getFitsSystemWindows())
                    ? insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom : 0;
            imeHeight = Math.max(0, bottom - navBottom);
        }
        activity.setImeHeight(imeHeight);
    }
}
