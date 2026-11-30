package com.termux.x11.utils;

import java.util.Objects;
import java.util.regex.PatternSyntaxException;

/**
 * Pure sizing and fallback policy for resizing the X display at the start of an IME animation.
 *
 * <p>Why this exists: Android animates the soft keyboard in and out over ~250-300 ms. Waiting for
 * {@code ViewTreeObserver.OnGlobalLayoutListener} + {@code getWindowVisibleDisplayFrame} keeps the
 * surface at its old height until the animation finishes, making the guest monitor refit and shell
 * relayout run serially after the keyboard has already stopped moving.
 *
 * <p>Instead, {@link FullscreenWorkaround} listens to {@code WindowInsetsAnimationCompat.Callback}
 * and {@code OnApplyWindowInsetsListener} for {@code WindowInsetsCompat.Type.ime()} on the root
 * content view that owns {@code LorieView} and the extra-keys bar, and drives this pure tracker:
 *
 * <ul>
 *   <li>At animation start ({@code onPrepare} -> end-state {@code onApplyWindowInsets} ->
 *       {@code onStart}), the content view's bottom inset jumps immediately to the animation's final
 *       target so {@code LorieView}'s surface and X root resize in parallel with the keyboard slide.
 *   <li>Per-frame {@code onProgress} ticks are ignored so the X root is never spammed mid-slide.
 *   <li>At {@code onEnd}, any cancelled or retargeted animation reconciles against settled insets.
 *   <li>On devices/OEMs that do not animate (or never dispatch {@code Type.ime()} insets), the
 *       tracker fails open to settled {@code OnApplyWindowInsets} or the legacy
 *       {@code getWindowVisibleDisplayFrame} fallback ({@link #computeLegacyFallbackBottom}).
 * </ul>
 *
 * <p>This class intentionally has zero Android runtime dependencies so every decision can be tested
 * directly on the JVM.
 */
public final class ImeResizePolicy {
    /**
     * Minimum X surface height preserved even if a malformed or split-screen inset covers the
     * window. Matches {@code fit-x11.py}'s 64 px minimum window size after half-resolution halving
     * ({@code 128 / 2 = 64}).
     */
    public static final int MIN_USABLE_HEIGHT_PX = 128;

    private ImeResizePolicy() {}

    /** Which signal produced the currently applied bottom inset. */
    public enum Source {
        NONE("none"),
        ANIMATION_START("anim-start"),
        WINDOW_INSETS("window-insets"),
        LEGACY_FALLBACK("legacy-fallback");

        public final String label;

        Source(String label) {
            this.label = label;
        }
    }

    /** Immutable X root size resolved from a surface size and Termux:X11's display preferences. */
    public static final class ScreenSize {
        public final int width;
        public final int height;

        public ScreenSize(int width, int height) {
            this.width = width;
            this.height = height;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ScreenSize)) return false;
            ScreenSize that = (ScreenSize) o;
            return width == that.width && height == that.height;
        }

        @Override
        public int hashCode() {
            return Objects.hash(width, height);
        }

        @Override
        public String toString() {
            return width + "x" + height;
        }
    }

    /**
     * Whether keyboard resizing is permitted via WindowInsets / WindowInsetsAnimation.
     *
     * <p>Requires {@code SOFT_INPUT_ADJUST_RESIZE}, {@code Reseed} enabled, and non-DeX mode.
     * Ancestor consumption (e.g. {@code DecorView} padding when non-fullscreen on Android 12-14)
     * is handled naturally because dispatched {@code Type.ime()} insets are already zeroed there.
     */
    public static boolean shouldResizeForInsets(
            boolean adjustResize,
            boolean reseedEnabled,
            boolean dexEnabled) {
        return adjustResize && reseedEnabled && !dexEnabled;
    }

    /**
     * Whether the legacy {@code getWindowVisibleDisplayFrame} fallback may run on this window.
     * Matches the historical {@link FullscreenWorkaround} gate so non-fullscreen or unfocused
     * windows are left alone when falling back.
     */
    public static boolean shouldUseLegacyFallback(
            boolean adjustResize,
            boolean reseedEnabled,
            boolean dexEnabled,
            boolean fullscreenPref,
            boolean flagFullscreen,
            boolean hasWindowFocus) {
        return shouldResizeForInsets(adjustResize, reseedEnabled, dexEnabled)
                && fullscreenPref
                && flagFullscreen
                && hasWindowFocus;
    }

    /** True when a {@code WindowInsetsAnimation} type mask includes the IME inset type. */
    public static boolean isImeAnimation(int typeMask, int imeMask) {
        return (typeMask & imeMask) != 0;
    }

    /**
     * Clamps a requested bottom inset so the X surface never collapses to zero or below
     * {@link #MIN_USABLE_HEIGHT_PX}. When {@code containerHeight <= 0} (before first layout),
     * positive insets pass through unclamped.
     */
    public static int clampBottomInset(int requestedBottom, int containerHeight) {
        if (requestedBottom <= 0) {
            return 0;
        }
        if (containerHeight <= 0) {
            return requestedBottom;
        }
        int minRemaining = Math.min(containerHeight, MIN_USABLE_HEIGHT_PX);
        int maxInset = Math.max(0, containerHeight - minRemaining);
        return Math.min(requestedBottom, maxInset);
    }

    /** The resulting X surface height after reserving {@code bottomInset} inside {@code containerHeight}. */
    public static int targetSurfaceHeight(int containerHeight, int bottomInset) {
        if (containerHeight <= 0) {
            return 0;
        }
        return Math.max(0, containerHeight - clampBottomInset(bottomInset, containerHeight));
    }

    /**
     * Computes the legacy {@code FullscreenWorkaround} bottom inset from the window visible display
     * frame when neither {@code WindowInsetsAnimation} nor {@code Type.ime()} insets are driving
     * the resize.
     *
     * <p>Preserves the historical {@code > rootHeight / 4} threshold (needed because the visible
     * frame cannot distinguish a status/nav bar from a keyboard) while deriving the needed bottom
     * padding from {@code containerHeight - usableHeightNow} so a top cutout outside the content
     * container or an ancestor-consumed inset is never subtracted twice.
     */
    public static int computeLegacyFallbackBottom(
            int rootHeight,
            int usableHeightNow,
            int containerHeight) {
        if (rootHeight <= 0 || usableHeightNow < 0) {
            return 0;
        }
        int heightDifference = rootHeight - usableHeightNow;
        if (heightDifference <= (rootHeight / 4)) {
            return 0;
        }
        int neededBottom = (containerHeight > 0)
                ? Math.max(0, containerHeight - usableHeightNow)
                : heightDifference;
        return clampBottomInset(neededBottom, containerHeight);
    }

    /**
     * Pure equivalent of {@link com.termux.x11.LorieView#getDimensionsFromSettings()}: resolves the
     * X root dimensions from the view's measured surface size and Termux:X11's display preferences.
     *
     * <p>On the software half-resolution path ({@code resolutionMode = "scaled"},
     * {@code displayScale = 200}), integer division {@code surfaceHeight * 100 / displayScale}
     * applies to the <em>resized</em> surface height (never the pre-keyboard display height),
     * matching what {@code LorieView} sends to Xlorie via {@code sendWindowChange}.
     */
    public static ScreenSize resolveScreenSize(
            int surfaceWidth,
            int surfaceHeight,
            String resolutionMode,
            int displayScale,
            String exactResolution,
            String customResolution,
            boolean adjustResolution) {
        int w = surfaceWidth;
        int h = surfaceHeight;
        String mode = resolutionMode != null ? resolutionMode : "native";
        switch (mode) {
            case "scaled": {
                int scale = displayScale > 0 ? displayScale : 100;
                w = surfaceWidth * 100 / scale;
                h = surfaceHeight * 100 / scale;
                break;
            }
            case "exact": {
                if (exactResolution != null) {
                    String[] resolution = exactResolution.split("x");
                    if (resolution.length >= 2) {
                        try {
                            w = Integer.parseInt(resolution[0]);
                            h = Integer.parseInt(resolution[1]);
                        } catch (NumberFormatException ignored) {
                            // Fail open to the measured surface dimensions.
                        }
                    }
                }
                break;
            }
            case "custom": {
                try {
                    if (customResolution != null) {
                        String[] resolution = customResolution.split("x");
                        w = Integer.parseInt(resolution[0]);
                        h = Integer.parseInt(resolution[1]);
                    } else {
                        w = 1280;
                        h = 1024;
                    }
                } catch (NumberFormatException | ArrayIndexOutOfBoundsException | PatternSyntaxException ignored) {
                    w = 1280;
                    h = 1024;
                }
                break;
            }
            default:
                // "native" (and anything unknown): pass surface size straight through.
                break;
        }

        if (adjustResolution && ((surfaceWidth < surfaceHeight && w > h) || (surfaceWidth > surfaceHeight && w < h))) {
            return new ScreenSize(h, w);
        }
        return new ScreenSize(w, h);
    }

    /**
     * Convenience composition: computes the X root size after reserving {@code bottomInset} for the
     * keyboard inside {@code containerHeight}, then applies Termux:X11's display resolution mode
     * (including half-resolution scaling).
     */
    public static ScreenSize resolveResizedScreenSize(
            int surfaceWidth,
            int containerHeight,
            int bottomInset,
            String resolutionMode,
            int displayScale,
            String exactResolution,
            String customResolution,
            boolean adjustResolution) {
        int resizedHeight = targetSurfaceHeight(containerHeight, bottomInset);
        return resolveScreenSize(
                surfaceWidth,
                resizedHeight,
                resolutionMode,
                displayScale,
                exactResolution,
                customResolution,
                adjustResolution);
    }

    /**
     * Stateful pure decision engine tracking active IME inset animations, settled WindowInsets,
     * and legacy global-layout fallback selection.
     */
    public static final class Tracker {
        private int appliedBottom = 0;
        private int activeAnimations = 0;
        private int preparingAnimations = 0;
        private boolean insetsUpdatedSincePrepare = false;
        private boolean prePrepareImeVisible = false;
        private int prePrepareDispatchedBottom = 0;
        private int prePrepareRootBottom = 0;
        private boolean insetsObservedIme = false;
        private boolean lastInsetsImeVisible = false;
        private int lastDispatchedImeBottom = 0;
        private int lastRootImeBottom = 0;
        private int lastAncestorConsumedBottom = 0;
        private Source lastSource = Source.NONE;

        public int appliedBottom() {
            return appliedBottom;
        }

        public boolean isAnimating() {
            return activeAnimations > 0;
        }

        public boolean hasObservedImeInsets() {
            return insetsObservedIme;
        }

        public Source lastSource() {
            return lastSource;
        }

        /**
         * Called from {@code WindowInsetsAnimationCompat.Callback#onPrepare} for an IME animation,
         * before the end-state insets are dispatched.
         */
        public void onAnimationPrepare() {
            insetsObservedIme = true;
            if (activeAnimations == 0) {
                prePrepareImeVisible = lastInsetsImeVisible || appliedBottom > 0;
                prePrepareDispatchedBottom = lastDispatchedImeBottom;
                prePrepareRootBottom = lastRootImeBottom;
            } else {
                // Overlapping animation: snapshot the latest target so the new animation's
                // end-state inset dispatch can be distinguished from an unrelated insets pass.
                prePrepareImeVisible = lastInsetsImeVisible;
                prePrepareDispatchedBottom = lastDispatchedImeBottom;
                prePrepareRootBottom = lastRootImeBottom;
            }
            activeAnimations++;
            preparingAnimations++;
            insetsUpdatedSincePrepare = false;
        }

        /**
         * Called from {@code OnApplyWindowInsetsListener#onApplyWindowInsets}.
         *
         * <p>On Android 11+, Android dispatches the <em>end-state</em> IME insets right between
         * {@code onPrepare} and {@code onStart} (frame 0 of the animation), so updating the bottom
         * inset here triggers the surface resize inside the very first traversal before the
         * keyboard has moved a single pixel. On devices without animation callbacks, this same
         * method receives the settled IME insets directly.
         */
        public int onApplyWindowInsets(
                boolean resizeAllowed,
                boolean imeVisible,
                int dispatchedImeBottom,
                int rootImeBottom,
                int containerHeight) {
            int safeDispatched = Math.max(0, dispatchedImeBottom);
            int safeRoot = Math.max(0, rootImeBottom);
            lastAncestorConsumedBottom = Math.max(0, safeRoot - safeDispatched);
            lastInsetsImeVisible = imeVisible;
            lastDispatchedImeBottom = safeDispatched;
            lastRootImeBottom = safeRoot;
            if (imeVisible || safeDispatched > 0 || safeRoot > 0) {
                insetsObservedIme = true;
            }
            if (preparingAnimations > 0) {
                boolean imeChanged = imeVisible != prePrepareImeVisible
                        || safeDispatched != prePrepareDispatchedBottom
                        || safeRoot != prePrepareRootBottom;
                if (imeChanged) {
                    insetsUpdatedSincePrepare = true;
                }
            }
            if (!resizeAllowed) {
                appliedBottom = 0;
                lastSource = Source.NONE;
                return 0;
            }
            int target = imeVisible ? clampBottomInset(safeDispatched, containerHeight) : 0;
            appliedBottom = target;
            lastSource = (activeAnimations > 0) ? Source.ANIMATION_START : Source.WINDOW_INSETS;
            return appliedBottom;
        }

        /**
         * Called from {@code WindowInsetsAnimationCompat.Callback#onStart} for an IME animation.
         *
         * <p>On standard Android 11+, {@link #onApplyWindowInsets} already ran with the end-state
         * insets during prepare, so this confirms and keeps that target without triggering a second
         * resize. If an OEM dispatches {@code onStart} before {@code onApplyWindowInsets} (or an
         * unrelated insets pass ran in between without changing IME state), this derives the final
         * target immediately from the animation bounds and direction.
         */
        public int onAnimationStart(
                boolean resizeAllowed,
                int boundsLowerBottom,
                int boundsUpperBottom,
                boolean hasRootInsets,
                boolean rootImeVisible,
                int rootImeBottom,
                int layoutAncestorBottomInset,
                int containerHeight) {
            insetsObservedIme = true;
            if (preparingAnimations > 0) {
                preparingAnimations--;
            }
            if (activeAnimations == 0) {
                prePrepareImeVisible = lastInsetsImeVisible || appliedBottom > 0;
                prePrepareDispatchedBottom = lastDispatchedImeBottom;
                prePrepareRootBottom = lastRootImeBottom;
                activeAnimations = 1;
            }
            if (!resizeAllowed) {
                appliedBottom = 0;
                lastSource = Source.NONE;
                return 0;
            }

            if (insetsUpdatedSincePrepare) {
                if (lastInsetsImeVisible
                        && lastDispatchedImeBottom == 0
                        && lastAncestorConsumedBottom == 0
                        && boundsUpperBottom > 0) {
                    int remaining = Math.max(0, boundsUpperBottom - Math.max(0, layoutAncestorBottomInset));
                    appliedBottom = clampBottomInset(remaining, containerHeight);
                    lastDispatchedImeBottom = remaining;
                }
                lastSource = Source.ANIMATION_START;
                return appliedBottom;
            }

            int safeRoot = Math.max(0, rootImeBottom);
            boolean rootChanged = hasRootInsets
                    && (rootImeVisible != prePrepareImeVisible || safeRoot != prePrepareRootBottom);
            boolean opening = rootChanged ? rootImeVisible : !prePrepareImeVisible;
            int ancestorConsumed = Math.max(0, layoutAncestorBottomInset);
            int rawTarget = opening
                    ? Math.max(Math.max(0, boundsUpperBottom), safeRoot)
                    : Math.max(0, boundsLowerBottom);
            int remaining = Math.max(0, rawTarget - ancestorConsumed);
            appliedBottom = clampBottomInset(remaining, containerHeight);
            lastInsetsImeVisible = opening;
            lastDispatchedImeBottom = remaining;
            lastRootImeBottom = rawTarget;
            lastAncestorConsumedBottom = Math.max(0, rawTarget - remaining);
            lastSource = Source.ANIMATION_START;
            return appliedBottom;
        }

        /**
         * Called on every {@code WindowInsetsAnimationCompat.Callback#onProgress} tick.
         *
         * <p>Deliberately a no-op: the X surface and root already moved to the final target at
         * animation start, so intermediate animation frames must not trigger per-frame X resizes.
         */
        public int onAnimationProgress() {
            return appliedBottom;
        }

        /**
         * Called from {@code WindowInsetsAnimationCompat.Callback#onEnd} for an IME animation.
         * Reconciles against the final settled insets once no IME animation remains active, so a
         * cancelled or retargeted animation never leaves the desktop at the wrong height.
         */
        public int onAnimationEnd(
                boolean resizeAllowed,
                boolean hasSettledInsets,
                boolean settledImeVisible,
                int settledRootImeBottom,
                int layoutAncestorBottomInset,
                int containerHeight) {
            if (activeAnimations > 0) {
                activeAnimations--;
            }
            if (preparingAnimations > activeAnimations) {
                preparingAnimations = activeAnimations;
            }
            if (!resizeAllowed) {
                appliedBottom = 0;
                lastSource = Source.NONE;
                return 0;
            }
            if (activeAnimations > 0) {
                return appliedBottom;
            }
            insetsUpdatedSincePrepare = false;
            if (!hasSettledInsets) {
                return appliedBottom;
            }
            if (!settledImeVisible) {
                lastInsetsImeVisible = false;
                lastDispatchedImeBottom = 0;
                lastRootImeBottom = 0;
                lastAncestorConsumedBottom = 0;
                appliedBottom = 0;
                return 0;
            }
            int safeRoot = Math.max(0, settledRootImeBottom);
            if (lastInsetsImeVisible && safeRoot == lastDispatchedImeBottom + lastAncestorConsumedBottom) {
                appliedBottom = clampBottomInset(lastDispatchedImeBottom, containerHeight);
                return appliedBottom;
            }
            int remaining = Math.max(0, safeRoot - Math.max(0, layoutAncestorBottomInset));
            lastInsetsImeVisible = true;
            lastDispatchedImeBottom = remaining;
            lastRootImeBottom = safeRoot;
            lastAncestorConsumedBottom = Math.max(0, safeRoot - remaining);
            appliedBottom = clampBottomInset(remaining, containerHeight);
            return appliedBottom;
        }

        /**
         * Called from the legacy {@code ViewTreeObserver.OnGlobalLayoutListener} fallback.
         *
         * <p>Yields whenever an IME animation is running or this window has observed real
         * {@code Type.ime()} insets, so stale {@code getWindowVisibleDisplayFrame} readings during
         * an animation can never revert an animation-start resize. Falls back to the legacy
         * visible-frame calculation only on devices where {@code Type.ime()} insets do not arrive.
         */
        public int onLegacyGlobalLayout(
                boolean resizeAllowed,
                boolean legacyConditionsMet,
                int rootHeight,
                int usableHeightNow,
                int containerHeight) {
            if (!resizeAllowed) {
                appliedBottom = 0;
                lastSource = Source.NONE;
                return 0;
            }
            if (activeAnimations > 0 || insetsObservedIme) {
                return appliedBottom;
            }
            if (!legacyConditionsMet) {
                return appliedBottom;
            }
            appliedBottom = computeLegacyFallbackBottom(rootHeight, usableHeightNow, containerHeight);
            lastSource = Source.LEGACY_FALLBACK;
            return appliedBottom;
        }

        /**
         * Clears transient animation counters across configuration changes (rotation, fold, display
         * move) so a dropped {@code onEnd} can never wedge subsequent inset updates.
         */
        public void onConfigurationChanged() {
            activeAnimations = 0;
            preparingAnimations = 0;
            insetsUpdatedSincePrepare = false;
        }
    }
}
