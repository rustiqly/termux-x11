package com.termux.x11.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Pure JVM tests for {@link ImeResizePolicy} inside the {@code termux-x11} submodule: verifies
 * animation-start resizing, settled-inset and legacy fallbacks, ancestor-consumed inset safety,
 * and half-resolution halving on the resized surface.
 */
public class ImeResizePolicyTest {
    private static final int TABLET_W = 3200;
    private static final int TABLET_H = 1971;
    private static final int KEYBOARD_H = 700;

    @Test
    public void resizesToFinalTargetAtAnimationStartAndIgnoresProgressFrames() {
        ImeResizePolicy.Tracker tracker = new ImeResizePolicy.Tracker();

        tracker.onAnimationPrepare();
        assertTrue(tracker.isAnimating());
        assertEquals(KEYBOARD_H, tracker.onApplyWindowInsets(true, true, KEYBOARD_H, KEYBOARD_H, TABLET_H));
        assertEquals(ImeResizePolicy.Source.ANIMATION_START, tracker.lastSource());
        assertEquals(KEYBOARD_H, tracker.onAnimationStart(true, 0, KEYBOARD_H, true, true, KEYBOARD_H, 0, TABLET_H));
        assertEquals(KEYBOARD_H, tracker.onAnimationProgress());
        assertEquals(KEYBOARD_H, tracker.onAnimationEnd(true, true, true, KEYBOARD_H, 0, TABLET_H));
        assertFalse(tracker.isAnimating());
    }

    @Test
    public void restoresFullHeightAtCloseAnimationStart() {
        ImeResizePolicy.Tracker tracker = new ImeResizePolicy.Tracker();
        tracker.onApplyWindowInsets(true, true, KEYBOARD_H, KEYBOARD_H, TABLET_H);

        tracker.onAnimationPrepare();
        assertEquals(0, tracker.onApplyWindowInsets(true, false, 0, 0, TABLET_H));
        assertEquals(0, tracker.onAnimationStart(true, 0, KEYBOARD_H, true, false, 0, 0, TABLET_H));
        assertEquals(0, tracker.onAnimationProgress());
        assertEquals(0, tracker.onAnimationEnd(true, true, false, 0, 0, TABLET_H));
    }

    @Test
    public void fallsBackToBoundsOnStartWhenApplyInsetsDidNotRunDuringPrepare() {
        ImeResizePolicy.Tracker tracker = new ImeResizePolicy.Tracker();

        tracker.onAnimationPrepare();
        assertEquals(KEYBOARD_H, tracker.onAnimationStart(true, 0, KEYBOARD_H, true, true, KEYBOARD_H, 0, TABLET_H));
        assertEquals(KEYBOARD_H, tracker.onAnimationEnd(true, true, true, KEYBOARD_H, 0, TABLET_H));
    }

    @Test
    public void fallsBackToSettledInsetsOrLegacyVisibleFrameWhenNotAnimating() {
        // Sub-case 1: settled WindowInsets without animation callback.
        ImeResizePolicy.Tracker insetsTracker = new ImeResizePolicy.Tracker();
        assertEquals(KEYBOARD_H, insetsTracker.onApplyWindowInsets(true, true, KEYBOARD_H, KEYBOARD_H, TABLET_H));
        assertEquals(ImeResizePolicy.Source.WINDOW_INSETS, insetsTracker.lastSource());

        // Sub-case 2: neither animation nor IME insets ever arrive -> legacy visible-frame fallback.
        ImeResizePolicy.Tracker legacyTracker = new ImeResizePolicy.Tracker();
        assertEquals(0, legacyTracker.onApplyWindowInsets(true, false, 0, 0, TABLET_H));
        assertEquals(
                KEYBOARD_H,
                legacyTracker.onLegacyGlobalLayout(true, true, TABLET_H, TABLET_H - KEYBOARD_H, TABLET_H));
        assertEquals(ImeResizePolicy.Source.LEGACY_FALLBACK, legacyTracker.lastSource());
        assertEquals(0, legacyTracker.onLegacyGlobalLayout(true, true, TABLET_H, TABLET_H, TABLET_H));
    }

    @Test
    public void legacyFallbackYieldsDuringAnimationAndAfterImeInsetsObserved() {
        ImeResizePolicy.Tracker tracker = new ImeResizePolicy.Tracker();

        tracker.onAnimationPrepare();
        assertEquals(KEYBOARD_H, tracker.onApplyWindowInsets(true, true, KEYBOARD_H, KEYBOARD_H, TABLET_H));
        // Stale full-height visible frame during open animation must not revert appliedBottom.
        assertEquals(KEYBOARD_H, tracker.onLegacyGlobalLayout(true, true, TABLET_H, TABLET_H, TABLET_H));
        tracker.onAnimationEnd(true, true, true, KEYBOARD_H, 0, TABLET_H);

        tracker.onAnimationPrepare();
        assertEquals(0, tracker.onApplyWindowInsets(true, false, 0, 0, TABLET_H));
        // Stale shrunk visible frame during close animation must not re-shrink the surface.
        assertEquals(0, tracker.onLegacyGlobalLayout(true, true, TABLET_H, TABLET_H - KEYBOARD_H, TABLET_H));
    }

    @Test
    public void neverDoubleSubtractsAncestorConsumedInsets() {
        ImeResizePolicy.Tracker tracker = new ImeResizePolicy.Tracker();
        int shrunk = TABLET_H - KEYBOARD_H;

        tracker.onAnimationPrepare();
        assertEquals(0, tracker.onApplyWindowInsets(true, true, 0, KEYBOARD_H, shrunk));
        assertEquals(0, tracker.onAnimationStart(true, 0, KEYBOARD_H, true, true, KEYBOARD_H, KEYBOARD_H, shrunk));
        assertEquals(0, tracker.onAnimationEnd(true, true, true, KEYBOARD_H, KEYBOARD_H, shrunk));
    }

    @Test
    public void halfResolutionHalvesResizedSurfaceNotPreKeyboardSurface() {
        ImeResizePolicy.ScreenSize nativeSize = ImeResizePolicy.resolveResizedScreenSize(
                TABLET_W, TABLET_H, KEYBOARD_H, "native", 100, "1280x1024", "1280x1024", true);
        assertEquals(new ImeResizePolicy.ScreenSize(3200, 1271), nativeSize);

        ImeResizePolicy.ScreenSize halfSize = ImeResizePolicy.resolveResizedScreenSize(
                TABLET_W, TABLET_H, KEYBOARD_H, "scaled", 200, "1280x1024", "1280x1024", true);
        assertEquals(new ImeResizePolicy.ScreenSize(1600, 635), halfSize);

        ImeResizePolicy.ScreenSize halfFull = ImeResizePolicy.resolveResizedScreenSize(
                TABLET_W, TABLET_H, 0, "scaled", 200, "1280x1024", "1280x1024", true);
        assertEquals(new ImeResizePolicy.ScreenSize(1600, 985), halfFull);
    }

    @Test
    public void clampsOversizedInsetToMinimumUsableSurfaceHeight() {
        int clamped = ImeResizePolicy.clampBottomInset(TABLET_H, TABLET_H);
        assertEquals(TABLET_H - ImeResizePolicy.MIN_USABLE_HEIGHT_PX, clamped);
        assertEquals(ImeResizePolicy.MIN_USABLE_HEIGHT_PX, ImeResizePolicy.targetSurfaceHeight(TABLET_H, clamped));
    }
}
