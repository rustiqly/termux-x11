package com.termux.x11.utils;

import java.util.Objects;
import java.util.regex.PatternSyntaxException;

/**
 * Pure sizing, coalescing, and fallback policy for resizing the X display at the start of an IME
 * animation.
 *
 * <p>Why this exists: Android animates the soft keyboard in and out over ~250-300 ms. Waiting for
 * {@code ViewTreeObserver.OnGlobalLayoutListener} + {@code getWindowVisibleDisplayFrame} keeps the
 * surface at its old height until the animation finishes, making the guest monitor refit and shell
 * relayout run serially after the keyboard has already stopped moving. Conversely, applying both
 * the animation-start target and a slightly different settled {@code onEnd} inset (or a rapid burst
 * of retargets) forces Hyprland, Quickshell, and every X client to repaint the full desktop twice
 * per keyboard toggle.
 *
 * <p>Instead, {@link FullscreenWorkaround} listens to {@code WindowInsetsAnimationCompat.Callback}
 * and {@code OnApplyWindowInsetsListener} for {@code WindowInsetsCompat.Type.ime()} on the root
 * content view that owns {@code LorieView} and the extra-keys bar, and drives this pure tracker:
 *
 * <ul>
 *   <li>At animation start ({@code onPrepare} -> end-state {@code onApplyWindowInsets} ->
 *       {@code onStart}), the cold/start resize applies immediately so {@code LorieView}'s surface
 *       and X root resize in parallel with the keyboard slide.
 *   <li>Per-frame {@code onProgress} ticks are ignored so the X root is never spammed mid-slide.
 *   <li>At {@code onEnd} (or subsequent inset updates), any candidate within
 *       {@link #IME_RESIZE_TOLERANCE_PX} of the already-applied inset is ignored (including smaller
 *       opposite-direction retargets), keeping a single resize per toggle.
 *   <li>Any candidate beyond tolerance arriving within {@link #IME_RESIZE_SETTLE_MS} of the
 *       previous applied resize is deferred to the end of the settle window, coalescing rapid
 *       bursts to the latest target and cancelling if the inset settles back within tolerance.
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

    /**
     * Maximum bottom-inset difference (in pixels) absorbed without issuing another X-root resize.
     * Prevents a second wholesale desktop repaint when the settled {@code onEnd} inset differs by
     * a few pixels from the animation-start target (e.g. suggestion strip or gesture-bar rounding).
     */
    public static final int IME_RESIZE_TOLERANCE_PX = 8;

    /**
     * Coalescing settle window (in milliseconds) after an applied X-root resize. A candidate beyond
     * {@link #IME_RESIZE_TOLERANCE_PX} arriving within this window is deferred until the window
     * elapses so rapid retarget bursts collapse to the latest value instead of thrashing.
     */
    public static final long IME_RESIZE_SETTLE_MS = 120L;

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

    /** Action the view layer should take for one evaluated IME inset candidate. */
    public enum Action {
        /** Apply {@link Decision#bottomInset} immediately as the X-root inset. */
        APPLY,
        /**
         * Defer {@link Decision#candidateBottom} until {@link Decision#deferDelayMs} ms elapse,
         * coalescing any further candidates in the window to the latest value.
         */
        DEFER,
        /** Keep {@link Decision#bottomInset} unchanged; do not resize the X root. */
        IGNORE
    }

    /**
     * Immutable policy decision carrying the action, applied and candidate insets, timing, and
     * structured {@code ime-resize:} log line formatting.
     */
    public static final class Decision {
        public final Action action;
        /** Bottom inset currently applied after this evaluation. */
        public final int bottomInset;
        /** Clamped candidate bottom inset considered by this evaluation. */
        public final int candidateBottom;
        /** Signed change {@code candidateBottom - previousAppliedBottom} in pixels. */
        public final int deltaPx;
        /** Milliseconds since the active/most recent animation started, or {@code -1} if none. */
        public final long elapsedSinceAnimStartMs;
        /** Remaining milliseconds before the deferred resize is due ({@code > 0} on {@link Action#DEFER}). */
        public final long deferDelayMs;
        /** True when any previously scheduled settle callback must be cancelled. */
        public final boolean cancelPending;
        /** Signal source that produced this candidate or applied resize. */
        public final Source source;
        /** Machine-readable reason when ignored or deferred; {@code null} on {@link Action#APPLY}. */
        public final String reason;

        public Decision(
                Action action,
                int bottomInset,
                int candidateBottom,
                int deltaPx,
                long elapsedSinceAnimStartMs,
                long deferDelayMs,
                boolean cancelPending,
                Source source,
                String reason) {
            this.action = Objects.requireNonNull(action, "action");
            this.bottomInset = bottomInset;
            this.candidateBottom = candidateBottom;
            this.deltaPx = deltaPx;
            this.elapsedSinceAnimStartMs = elapsedSinceAnimStartMs;
            this.deferDelayMs = deferDelayMs;
            this.cancelPending = cancelPending;
            this.source = Objects.requireNonNull(source, "source");
            this.reason = reason;
        }

        /**
         * Formats one structured {@code Phoshdroid} log line for this decision:
         * <ul>
         *   <li>Applied resize:
         *       {@code ime-resize: <w>x<h> src=<src> delta=<px> t=<ms>}</li>
         *   <li>Deferred candidate:
         *       {@code ime-resize: ignored <w>x<h> src=<src> delta=<px> t=<ms> reason=<reason> defer=<ms>ms}</li>
         *   <li>Ignored candidate:
         *       {@code ime-resize: ignored <w>x<h> src=<src> delta=<px> t=<ms> reason=<reason>}</li>
         * </ul>
         */
        public String formatLogLine(int width, int height) {
            if (action == Action.APPLY) {
                return "ime-resize: " + width + "x" + height
                        + " src=" + source.label
                        + " delta=" + deltaPx
                        + " t=" + elapsedSinceAnimStartMs;
            }
            String line = "ime-resize: ignored " + width + "x" + height
                    + " src=" + source.label
                    + " delta=" + deltaPx
                    + " t=" + elapsedSinceAnimStartMs
                    + " reason=" + (reason != null ? reason : "unknown");
            if (action == Action.DEFER) {
                return line + " defer=" + deferDelayMs + "ms";
            }
            return line;
        }

        public String formatLogLine(ScreenSize size) {
            return formatLogLine(size.width, size.height);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Decision)) return false;
            Decision that = (Decision) o;
            return bottomInset == that.bottomInset
                    && candidateBottom == that.candidateBottom
                    && deltaPx == that.deltaPx
                    && elapsedSinceAnimStartMs == that.elapsedSinceAnimStartMs
                    && deferDelayMs == that.deferDelayMs
                    && cancelPending == that.cancelPending
                    && action == that.action
                    && source == that.source
                    && Objects.equals(reason, that.reason);
        }

        @Override
        public int hashCode() {
            return Objects.hash(
                    action,
                    bottomInset,
                    candidateBottom,
                    deltaPx,
                    elapsedSinceAnimStartMs,
                    deferDelayMs,
                    cancelPending,
                    source,
                    reason);
        }

        @Override
        public String toString() {
            return "Decision{action=" + action
                    + ", bottom=" + bottomInset
                    + ", candidate=" + candidateBottom
                    + ", delta=" + deltaPx
                    + ", t=" + elapsedSinceAnimStartMs
                    + ", defer=" + deferDelayMs
                    + ", cancelPending=" + cancelPending
                    + ", src=" + source.label
                    + ", reason=" + reason
                    + "}";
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
     * Pure deduplication guard for {@code LorieView.sendWindowChange(w, h, framerate, name)}.
     *
     * <p>Suppresses identical back-to-back native window-change calls on an active X connection
     * (such as redundant {@code surfaceChanged} passes or half-resolution division mapping a minor
     * surface tweak to the exact same X-root dimensions), while resetting whenever the X connection
     * or surface is torn down so every reconnect delivers its initial geometry.
     */
    public static final class WindowChangeGate {
        private int lastWidth = -1;
        private int lastHeight = -1;
        private int lastFramerate = -1;
        private String lastOutputName = null;

        public void reset() {
            lastWidth = -1;
            lastHeight = -1;
            lastFramerate = -1;
            lastOutputName = null;
        }

        public boolean shouldSend(
                boolean connected,
                int width,
                int height,
                int framerate,
                String outputName) {
            if (!connected || width <= 0 || height <= 0) {
                reset();
                return true;
            }
            if (width == lastWidth
                    && height == lastHeight
                    && framerate == lastFramerate
                    && Objects.equals(outputName, lastOutputName)) {
                return false;
            }
            lastWidth = width;
            lastHeight = height;
            lastFramerate = framerate;
            lastOutputName = outputName;
            return true;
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
     * tolerance/settle-window coalescing, and legacy global-layout fallback selection.
     */
    public static final class Tracker {
        private final int tolerancePx;
        private final long settleMs;

        private int appliedBottom = 0;
        private int lastAppliedDirection = 0;
        private boolean hasAppliedResize = false;
        private long lastAppliedAtMs = 0L;

        private boolean hasPending = false;
        private int pendingBottom = 0;
        private Source pendingSource = Source.NONE;
        private long pendingDueAtMs = 0L;

        private boolean hasAnimationStart = false;
        private long animationStartMs = 0L;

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
        private Decision lastDecision = null;
        private long syntheticNowMs = 0L;

        /** Creates a tracker with the production coalescing constants. */
        public Tracker() {
            this(IME_RESIZE_TOLERANCE_PX, IME_RESIZE_SETTLE_MS);
        }

        /**
         * Creates a tracker with explicit tolerance and settle-window parameters (useful for
         * comparing the uncoalesced {@code (0, 0)} baseline against production coalescing in JVM
         * harnesses).
         */
        public Tracker(int tolerancePx, long settleMs) {
            this.tolerancePx = Math.max(0, tolerancePx);
            this.settleMs = Math.max(0L, settleMs);
        }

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

        public boolean hasPendingResize() {
            return hasPending;
        }

        public int pendingBottom() {
            return pendingBottom;
        }

        public long pendingDueAtMs() {
            return pendingDueAtMs;
        }

        public Decision lastDecision() {
            return lastDecision;
        }

        /**
         * Called from {@code WindowInsetsAnimationCompat.Callback#onPrepare} for an IME animation,
         * before the end-state insets are dispatched.
         */
        public void onAnimationPrepare() {
            syntheticNowMs += Math.max(1L, settleMs);
            onAnimationPrepare(syntheticNowMs);
        }

        /**
         * Timestamped {@code onPrepare}: marks the start time of this IME animation transition for
         * {@code t=<ms>} instrumentation.
         */
        public void onAnimationPrepare(long nowMs) {
            insetsObservedIme = true;
            hasAnimationStart = true;
            animationStartMs = nowMs;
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
         * No-timestamp convenience overload of {@link #onApplyWindowInsets} advancing past the
         * settle window so existing callers without a clock keep immediate behavior while still
         * enforcing pixel tolerance.
         */
        public int onApplyWindowInsets(
                boolean resizeAllowed,
                boolean imeVisible,
                int dispatchedImeBottom,
                int rootImeBottom,
                int containerHeight) {
            syntheticNowMs += Math.max(1L, settleMs);
            return onApplyWindowInsets(
                    resizeAllowed,
                    imeVisible,
                    dispatchedImeBottom,
                    rootImeBottom,
                    containerHeight,
                    syntheticNowMs).bottomInset;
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
        public Decision onApplyWindowInsets(
                boolean resizeAllowed,
                boolean imeVisible,
                int dispatchedImeBottom,
                int rootImeBottom,
                int containerHeight,
                long nowMs) {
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
                return handleResizeDisallowed(nowMs);
            }
            int candidate = imeVisible ? clampBottomInset(safeDispatched, containerHeight) : 0;
            Source src = (activeAnimations > 0) ? Source.ANIMATION_START : Source.WINDOW_INSETS;
            return evaluateCandidate(candidate, src, nowMs);
        }

        /** No-timestamp convenience overload of {@link #onAnimationStart}. */
        public int onAnimationStart(
                boolean resizeAllowed,
                int boundsLowerBottom,
                int boundsUpperBottom,
                boolean hasRootInsets,
                boolean rootImeVisible,
                int rootImeBottom,
                int layoutAncestorBottomInset,
                int containerHeight) {
            syntheticNowMs += Math.max(1L, settleMs);
            return onAnimationStart(
                    resizeAllowed,
                    boundsLowerBottom,
                    boundsUpperBottom,
                    hasRootInsets,
                    rootImeVisible,
                    rootImeBottom,
                    layoutAncestorBottomInset,
                    containerHeight,
                    syntheticNowMs).bottomInset;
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
        public Decision onAnimationStart(
                boolean resizeAllowed,
                int boundsLowerBottom,
                int boundsUpperBottom,
                boolean hasRootInsets,
                boolean rootImeVisible,
                int rootImeBottom,
                int layoutAncestorBottomInset,
                int containerHeight,
                long nowMs) {
            insetsObservedIme = true;
            if (preparingAnimations > 0) {
                preparingAnimations--;
            }
            if (activeAnimations == 0) {
                hasAnimationStart = true;
                animationStartMs = nowMs;
                prePrepareImeVisible = lastInsetsImeVisible || appliedBottom > 0;
                prePrepareDispatchedBottom = lastDispatchedImeBottom;
                prePrepareRootBottom = lastRootImeBottom;
                activeAnimations = 1;
            }
            if (!resizeAllowed) {
                return handleResizeDisallowed(nowMs);
            }

            if (insetsUpdatedSincePrepare) {
                int candidate;
                if (lastInsetsImeVisible
                        && lastDispatchedImeBottom == 0
                        && lastAncestorConsumedBottom == 0
                        && boundsUpperBottom > 0) {
                    int remaining = Math.max(0, boundsUpperBottom - Math.max(0, layoutAncestorBottomInset));
                    lastDispatchedImeBottom = remaining;
                    candidate = clampBottomInset(remaining, containerHeight);
                } else {
                    candidate = lastInsetsImeVisible
                            ? clampBottomInset(lastDispatchedImeBottom, containerHeight)
                            : 0;
                }
                return evaluateCandidate(candidate, Source.ANIMATION_START, nowMs);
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
            int candidate = clampBottomInset(remaining, containerHeight);
            lastInsetsImeVisible = opening;
            lastDispatchedImeBottom = remaining;
            lastRootImeBottom = rawTarget;
            lastAncestorConsumedBottom = Math.max(0, rawTarget - remaining);
            return evaluateCandidate(candidate, Source.ANIMATION_START, nowMs);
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

        /** No-timestamp convenience overload of {@link #onAnimationEnd}. */
        public int onAnimationEnd(
                boolean resizeAllowed,
                boolean hasSettledInsets,
                boolean settledImeVisible,
                int settledRootImeBottom,
                int layoutAncestorBottomInset,
                int containerHeight) {
            syntheticNowMs += Math.max(1L, settleMs);
            return onAnimationEnd(
                    resizeAllowed,
                    hasSettledInsets,
                    settledImeVisible,
                    settledRootImeBottom,
                    layoutAncestorBottomInset,
                    containerHeight,
                    syntheticNowMs).bottomInset;
        }

        /**
         * Called from {@code WindowInsetsAnimationCompat.Callback#onEnd} for an IME animation.
         * Reconciles against the final settled insets once no IME animation remains active,
         * ignoring differences within {@link #IME_RESIZE_TOLERANCE_PX} so a toggle with minor
         * target-vs-settled drift still produces only one X-root resize.
         */
        public Decision onAnimationEnd(
                boolean resizeAllowed,
                boolean hasSettledInsets,
                boolean settledImeVisible,
                int settledRootImeBottom,
                int layoutAncestorBottomInset,
                int containerHeight,
                long nowMs) {
            if (activeAnimations > 0) {
                activeAnimations--;
            }
            if (preparingAnimations > activeAnimations) {
                preparingAnimations = activeAnimations;
            }
            if (!resizeAllowed) {
                return handleResizeDisallowed(nowMs);
            }
            if (activeAnimations > 0) {
                return ignore(appliedBottom, Source.WINDOW_INSETS, nowMs, false, "still-animating");
            }
            insetsUpdatedSincePrepare = false;
            if (!hasSettledInsets) {
                return ignore(appliedBottom, Source.WINDOW_INSETS, nowMs, false, "no-settled-insets");
            }
            if (!settledImeVisible) {
                lastInsetsImeVisible = false;
                lastDispatchedImeBottom = 0;
                lastRootImeBottom = 0;
                lastAncestorConsumedBottom = 0;
                return evaluateCandidate(0, Source.WINDOW_INSETS, nowMs);
            }
            int safeRoot = Math.max(0, settledRootImeBottom);
            if (lastInsetsImeVisible && safeRoot == lastDispatchedImeBottom + lastAncestorConsumedBottom) {
                int candidate = clampBottomInset(lastDispatchedImeBottom, containerHeight);
                return evaluateCandidate(candidate, Source.WINDOW_INSETS, nowMs);
            }
            int remaining = Math.max(0, safeRoot - Math.max(0, layoutAncestorBottomInset));
            lastInsetsImeVisible = true;
            lastDispatchedImeBottom = remaining;
            lastRootImeBottom = safeRoot;
            lastAncestorConsumedBottom = Math.max(0, safeRoot - remaining);
            int candidate = clampBottomInset(remaining, containerHeight);
            return evaluateCandidate(candidate, Source.WINDOW_INSETS, nowMs);
        }

        /**
         * Flushes a previously deferred resize once the {@link #IME_RESIZE_SETTLE_MS} window has
         * elapsed. If invoked early, returns {@link Action#DEFER} with the remaining delay; if the
         * pending resize was already cancelled or superseded, returns {@link Action#IGNORE}.
         */
        public Decision onSettleTimeout(long nowMs) {
            if (!hasPending) {
                return ignore(appliedBottom, lastSource, nowMs, false, "no-pending");
            }
            if (settleMs > 0L
                    && hasAppliedResize
                    && nowMs >= lastAppliedAtMs
                    && (nowMs - lastAppliedAtMs) < settleMs) {
                long remaining = Math.max(1L, (lastAppliedAtMs + settleMs) - nowMs);
                return record(new Decision(
                        Action.DEFER,
                        appliedBottom,
                        pendingBottom,
                        pendingBottom - appliedBottom,
                        elapsedSinceAnimStart(nowMs),
                        remaining,
                        false,
                        pendingSource,
                        "settle-window"));
            }
            int candidate = pendingBottom;
            Source src = pendingSource;
            hasPending = false;
            int delta = candidate - appliedBottom;
            if (delta == 0) {
                return ignore(candidate, src, nowMs, false, "unchanged");
            }
            if (Math.abs(delta) <= tolerancePx) {
                return ignore(candidate, src, nowMs, false, toleranceReason(delta));
            }
            return applyNow(candidate, src, nowMs, false, true);
        }

        /** No-timestamp convenience overload of {@link #onLegacyGlobalLayout}. */
        public int onLegacyGlobalLayout(
                boolean resizeAllowed,
                boolean legacyConditionsMet,
                int rootHeight,
                int usableHeightNow,
                int containerHeight) {
            syntheticNowMs += Math.max(1L, settleMs);
            return onLegacyGlobalLayout(
                    resizeAllowed,
                    legacyConditionsMet,
                    rootHeight,
                    usableHeightNow,
                    containerHeight,
                    syntheticNowMs).bottomInset;
        }

        /**
         * Called from the legacy {@code ViewTreeObserver.OnGlobalLayoutListener} fallback.
         *
         * <p>Yields whenever an IME animation is running or this window has observed real
         * {@code Type.ime()} insets, so stale {@code getWindowVisibleDisplayFrame} readings during
         * an animation can never revert an animation-start resize. Falls back to the legacy
         * visible-frame calculation unchanged on devices where {@code Type.ime()} insets do not
         * arrive.
         */
        public Decision onLegacyGlobalLayout(
                boolean resizeAllowed,
                boolean legacyConditionsMet,
                int rootHeight,
                int usableHeightNow,
                int containerHeight,
                long nowMs) {
            if (!resizeAllowed) {
                return handleResizeDisallowed(nowMs);
            }
            if (activeAnimations > 0) {
                return ignore(appliedBottom, Source.LEGACY_FALLBACK, nowMs, false, "animating");
            }
            if (insetsObservedIme) {
                return ignore(appliedBottom, Source.LEGACY_FALLBACK, nowMs, false, "ime-insets-active");
            }
            if (!legacyConditionsMet) {
                return ignore(appliedBottom, Source.LEGACY_FALLBACK, nowMs, false, "legacy-disabled");
            }
            int candidate = computeLegacyFallbackBottom(rootHeight, usableHeightNow, containerHeight);
            if (candidate == appliedBottom) {
                return ignore(candidate, Source.LEGACY_FALLBACK, nowMs, false, "unchanged");
            }
            boolean hadPending = hasPending;
            hasPending = false;
            return applyNow(candidate, Source.LEGACY_FALLBACK, nowMs, hadPending, false);
        }

        /**
         * Clears transient animation and settle state across configuration changes (rotation, fold,
         * display move) so a dropped {@code onEnd} or stale deferred portrait inset can never wedge
         * or overwrite subsequent inset updates.
         */
        public void onConfigurationChanged() {
            activeAnimations = 0;
            preparingAnimations = 0;
            insetsUpdatedSincePrepare = false;
            hasPending = false;
            hasAppliedResize = false;
            hasAnimationStart = false;
            lastAppliedDirection = 0;
        }

        private Decision handleResizeDisallowed(long nowMs) {
            boolean hadPending = hasPending;
            hasPending = false;
            if (appliedBottom == 0) {
                lastSource = Source.NONE;
                hasAppliedResize = false;
                lastAppliedDirection = 0;
                return ignore(0, Source.NONE, nowMs, hadPending, "resize-disallowed");
            }
            return applyNow(0, Source.NONE, nowMs, hadPending, false);
        }

        private Decision evaluateCandidate(int candidate, Source source, long nowMs) {
            int delta = candidate - appliedBottom;
            int absDelta = Math.abs(delta);

            if (delta == 0) {
                boolean hadPending = hasPending;
                hasPending = false;
                return ignore(candidate, source, nowMs, hadPending, "unchanged");
            }
            if (absDelta <= tolerancePx) {
                boolean hadPending = hasPending;
                hasPending = false;
                return ignore(candidate, source, nowMs, hadPending, toleranceReason(delta));
            }

            boolean inSettleWindow = settleMs > 0L
                    && hasAppliedResize
                    && nowMs >= lastAppliedAtMs
                    && (nowMs - lastAppliedAtMs) < settleMs;
            if (inSettleWindow) {
                long dueAt = lastAppliedAtMs + settleMs;
                long delay = Math.max(1L, dueAt - nowMs);
                if (hasPending && pendingBottom == candidate) {
                    pendingSource = source;
                    pendingDueAtMs = dueAt;
                    return ignore(candidate, source, nowMs, false, "already-deferred");
                }
                hasPending = true;
                pendingBottom = candidate;
                pendingSource = source;
                pendingDueAtMs = dueAt;
                return record(new Decision(
                        Action.DEFER,
                        appliedBottom,
                        candidate,
                        delta,
                        elapsedSinceAnimStart(nowMs),
                        delay,
                        false,
                        source,
                        "settle-window"));
            }

            boolean hadPending = hasPending;
            hasPending = false;
            return applyNow(candidate, source, nowMs, hadPending, true);
        }

        private String toleranceReason(int delta) {
            int dir = Integer.compare(delta, 0);
            if (lastAppliedDirection != 0 && dir == -lastAppliedDirection) {
                return "opposite-within-tolerance";
            }
            return "within-tolerance";
        }

        private long elapsedSinceAnimStart(long nowMs) {
            if (!hasAnimationStart) {
                return -1L;
            }
            return Math.max(0L, nowMs - animationStartMs);
        }

        private Decision record(Decision decision) {
            lastDecision = decision;
            return decision;
        }

        private Decision ignore(int candidate, Source source, long nowMs, boolean cancelPending, String reason) {
            int delta = candidate - appliedBottom;
            return record(new Decision(
                    Action.IGNORE,
                    appliedBottom,
                    candidate,
                    delta,
                    elapsedSinceAnimStart(nowMs),
                    0L,
                    cancelPending,
                    source,
                    reason));
        }

        private Decision applyNow(
                int candidate,
                Source source,
                long nowMs,
                boolean cancelPending,
                boolean trackSettle) {
            int delta = candidate - appliedBottom;
            appliedBottom = candidate;
            lastSource = source;
            if (delta != 0) {
                lastAppliedDirection = Integer.compare(delta, 0);
            }
            if (trackSettle) {
                hasAppliedResize = true;
                lastAppliedAtMs = nowMs;
            } else {
                hasAppliedResize = false;
            }
            return record(new Decision(
                    Action.APPLY,
                    appliedBottom,
                    candidate,
                    delta,
                    elapsedSinceAnimStart(nowMs),
                    0L,
                    cancelPending,
                    source,
                    null));
        }
    }
}
