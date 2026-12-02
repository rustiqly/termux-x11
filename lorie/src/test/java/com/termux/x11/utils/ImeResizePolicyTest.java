package com.termux.x11.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure JVM tests for {@link ImeResizePolicy} inside the {@code termux-x11} submodule: verifies
 * animation-start resizing, tolerance &amp; settle-window coalescing, opposite-direction retarget
 * protection, structured instrumentation logs, cancelled animations, settled-inset and legacy
 * fallbacks, ancestor-consumed inset safety, half-resolution halving, and {@code sendWindowChange}
 * deduplication.
 */
public class ImeResizePolicyTest {
    private static final int TABLET_W = 3200;
    private static final int TABLET_H = 1971;
    private static final int KEYBOARD_H = 700;

    private static final int PHONE_W = 1080;
    private static final int PHONE_H = 2520;

    // ---- Constants ----

    @Test
    public void exposesCoalescingAndMinimumHeightConstants() {
        assertEquals(8, ImeResizePolicy.IME_RESIZE_TOLERANCE_PX);
        assertEquals(120L, ImeResizePolicy.IME_RESIZE_SETTLE_MS);
        assertEquals(128, ImeResizePolicy.MIN_USABLE_HEIGHT_PX);
    }

    // ---- Existing baseline behavior (no-timestamp overloads) ----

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

    // ---- Coalescing: tolerance, opposite direction, settle window, cancel, legacy ----

    @Test
    public void targetThenSettledWithinToleranceProducesExactlyOneResize() {
        ImeResizePolicy.Tracker tracker = new ImeResizePolicy.Tracker();
        int appliedCount = 0;

        tracker.onAnimationPrepare(1000L);
        ImeResizePolicy.Decision start = tracker.onApplyWindowInsets(true, true, 1100, 1100, PHONE_H, 1000L);
        assertEquals(ImeResizePolicy.Action.APPLY, start.action);
        assertEquals(1100, start.bottomInset);
        assertEquals(1100, start.deltaPx);
        assertEquals(0L, start.elapsedSinceAnimStartMs);
        assertEquals(ImeResizePolicy.Source.ANIMATION_START, start.source);
        assertNull(start.reason);
        assertEquals("ime-resize: 1080x1420 src=anim-start delta=1100 t=0", start.formatLogLine(PHONE_W, PHONE_H - 1100));
        appliedCount++;

        ImeResizePolicy.Decision onStart =
                tracker.onAnimationStart(true, 0, 1100, true, true, 1100, 0, PHONE_H, 1004L);
        assertEquals(ImeResizePolicy.Action.IGNORE, onStart.action);
        assertEquals("unchanged", onStart.reason);
        assertEquals(1100, tracker.appliedBottom());

        // Settled inset is 4 px smaller (opposite direction, within 8 px tolerance): must keep 1100.
        ImeResizePolicy.Decision end =
                tracker.onAnimationEnd(true, true, true, 1096, 0, PHONE_H, 1260L);
        assertEquals(ImeResizePolicy.Action.IGNORE, end.action);
        assertEquals(1100, end.bottomInset);
        assertEquals(1096, end.candidateBottom);
        assertEquals(-4, end.deltaPx);
        assertEquals(260L, end.elapsedSinceAnimStartMs);
        assertEquals("opposite-within-tolerance", end.reason);
        assertEquals(
                "ime-resize: ignored 1080x1424 src=window-insets delta=-4 t=260 reason=opposite-within-tolerance",
                end.formatLogLine(PHONE_W, PHONE_H - 1096));
        assertEquals(1100, tracker.appliedBottom());
        assertEquals(ImeResizePolicy.Source.ANIMATION_START, tracker.lastSource());
        assertEquals(1, appliedCount);
    }

    @Test
    public void toleranceBoundaryAllowsEightPxAbsorptionAndResizesAtNinePx() {
        ImeResizePolicy.Tracker tracker = new ImeResizePolicy.Tracker();

        tracker.onAnimationPrepare(0L);
        ImeResizePolicy.Decision open = tracker.onApplyWindowInsets(true, true, 1100, 1100, PHONE_H, 0L);
        assertEquals(ImeResizePolicy.Action.APPLY, open.action);

        // Exact boundary (-8 px, opposite direction): absorbed, keeps 1100.
        ImeResizePolicy.Decision atBoundary =
                tracker.onAnimationEnd(true, true, true, 1092, 0, PHONE_H, 260L);
        assertEquals(ImeResizePolicy.Action.IGNORE, atBoundary.action);
        assertEquals("opposite-within-tolerance", atBoundary.reason);
        assertEquals(1100, tracker.appliedBottom());

        // Same-direction +8 px nudge: also absorbed, keeps 1100.
        ImeResizePolicy.Decision sameDirBoundary =
                tracker.onApplyWindowInsets(true, true, 1108, 1108, PHONE_H, 400L);
        assertEquals(ImeResizePolicy.Action.IGNORE, sameDirBoundary.action);
        assertEquals("within-tolerance", sameDirBoundary.reason);
        assertEquals(1100, tracker.appliedBottom());

        // 9 px beyond applied (1109): real change beyond tolerance -> applies immediately (past settle window).
        ImeResizePolicy.Decision beyond =
                tracker.onApplyWindowInsets(true, true, 1109, 1109, PHONE_H, 600L);
        assertEquals(ImeResizePolicy.Action.APPLY, beyond.action);
        assertEquals(1109, beyond.bottomInset);
        assertEquals(9, beyond.deltaPx);
    }

    @Test
    public void realChangeBeyondToleranceProducesTwoResizes() {
        ImeResizePolicy.Tracker tracker = new ImeResizePolicy.Tracker();
        int appliedCount = 0;

        tracker.onAnimationPrepare(500L);
        ImeResizePolicy.Decision start = tracker.onApplyWindowInsets(true, true, 1100, 1100, PHONE_H, 500L);
        assertEquals(ImeResizePolicy.Action.APPLY, start.action);
        appliedCount++;

        tracker.onAnimationStart(true, 0, 1100, true, true, 1100, 0, PHONE_H, 502L);

        // Real change at end (e.g. suggestion/emoji bar added +40 px > 8 px tolerance, after 260 ms > 120 ms).
        ImeResizePolicy.Decision end =
                tracker.onAnimationEnd(true, true, true, 1140, 0, PHONE_H, 760L);
        assertEquals(ImeResizePolicy.Action.APPLY, end.action);
        assertEquals(1140, end.bottomInset);
        assertEquals(40, end.deltaPx);
        assertEquals(260L, end.elapsedSinceAnimStartMs);
        assertEquals(ImeResizePolicy.Source.WINDOW_INSETS, end.source);
        appliedCount++;

        assertEquals(2, appliedCount);
        assertEquals(1140, tracker.appliedBottom());
    }

    @Test
    public void coldStartAppliesImmediatelyEvenAtTimestampZero() {
        ImeResizePolicy.Tracker tracker = new ImeResizePolicy.Tracker();

        tracker.onAnimationPrepare(0L);
        ImeResizePolicy.Decision first = tracker.onApplyWindowInsets(true, true, 1100, 1100, PHONE_H, 0L);
        assertEquals(ImeResizePolicy.Action.APPLY, first.action);
        assertEquals(1100, first.bottomInset);
        assertFalse(tracker.hasPendingResize());
    }

    @Test
    public void deferralCoalescesRapidCandidatesToLaterValueInOrder() {
        ImeResizePolicy.Tracker tracker = new ImeResizePolicy.Tracker();

        // t = 1000: cold animation-start applies immediately.
        tracker.onAnimationPrepare(1000L);
        ImeResizePolicy.Decision first = tracker.onApplyWindowInsets(true, true, 1100, 1100, PHONE_H, 1000L);
        assertEquals(ImeResizePolicy.Action.APPLY, first.action);
        assertEquals(1100, tracker.appliedBottom());

        // t = 1040 (40 ms < 120 ms): retarget to 1150 is deferred to t = 1120 (80 ms delay).
        ImeResizePolicy.Decision defer1 = tracker.onApplyWindowInsets(true, true, 1150, 1150, PHONE_H, 1040L);
        assertEquals(ImeResizePolicy.Action.DEFER, defer1.action);
        assertEquals(1100, defer1.bottomInset);
        assertEquals(1150, defer1.candidateBottom);
        assertEquals(50, defer1.deltaPx);
        assertEquals(80L, defer1.deferDelayMs);
        assertEquals("settle-window", defer1.reason);
        assertEquals(
                "ime-resize: ignored 1080x1370 src=anim-start delta=50 t=40 reason=settle-window defer=80ms",
                defer1.formatLogLine(PHONE_W, PHONE_H - 1150));
        assertTrue(tracker.hasPendingResize());
        assertEquals(1150, tracker.pendingBottom());
        assertEquals(1120L, tracker.pendingDueAtMs());

        // t = 1080 (80 ms < 120 ms): later retarget to 1180 replaces pending 1150; still due at 1120.
        ImeResizePolicy.Decision defer2 = tracker.onApplyWindowInsets(true, true, 1180, 1180, PHONE_H, 1080L);
        assertEquals(ImeResizePolicy.Action.DEFER, defer2.action);
        assertEquals(1100, defer2.bottomInset);
        assertEquals(1180, defer2.candidateBottom);
        assertEquals(40L, defer2.deferDelayMs);
        assertEquals(1180, tracker.pendingBottom());
        assertEquals(1120L, tracker.pendingDueAtMs());

        // Duplicate 1180 at t = 1085 does not churn or cancel the pending resize.
        ImeResizePolicy.Decision dup = tracker.onApplyWindowInsets(true, true, 1180, 1180, PHONE_H, 1085L);
        assertEquals(ImeResizePolicy.Action.IGNORE, dup.action);
        assertEquals("already-deferred", dup.reason);
        assertFalse(dup.cancelPending);
        assertTrue(tracker.hasPendingResize());

        // Premature timeout at t = 1100 keeps waiting 20 ms.
        ImeResizePolicy.Decision early = tracker.onSettleTimeout(1100L);
        assertEquals(ImeResizePolicy.Action.DEFER, early.action);
        assertEquals(20L, early.deferDelayMs);
        assertEquals(1100, tracker.appliedBottom());

        // At t = 1120 (exact settle deadline): applies the LATER value 1180, never 1150.
        ImeResizePolicy.Decision flushed = tracker.onSettleTimeout(1120L);
        assertEquals(ImeResizePolicy.Action.APPLY, flushed.action);
        assertEquals(1180, flushed.bottomInset);
        assertEquals(80, flushed.deltaPx);
        assertEquals(120L, flushed.elapsedSinceAnimStartMs);
        assertFalse(tracker.hasPendingResize());
        assertEquals(1180, tracker.appliedBottom());

        // Duplicate timeout firing afterwards is a clean no-op.
        ImeResizePolicy.Decision stale = tracker.onSettleTimeout(1125L);
        assertEquals(ImeResizePolicy.Action.IGNORE, stale.action);
        assertEquals("no-pending", stale.reason);
    }

    @Test
    public void oppositeDirectionBounceWithinSettleWindowCancelsPendingResize() {
        ImeResizePolicy.Tracker tracker = new ImeResizePolicy.Tracker();

        // Start open at 1158, then start closing to 0 at t = 2000 (cold/settled -> immediate).
        assertEquals(
                ImeResizePolicy.Action.APPLY,
                tracker.onApplyWindowInsets(true, true, 1158, 1158, PHONE_H, 0L).action);

        tracker.onAnimationPrepare(2000L);
        ImeResizePolicy.Decision close = tracker.onApplyWindowInsets(true, false, 0, 0, PHONE_H, 2000L);
        assertEquals(ImeResizePolicy.Action.APPLY, close.action);
        assertEquals(0, close.bottomInset);

        // 33 ms later: transient opposite-direction window-insets bounce back to 1158 -> DEFERRED.
        ImeResizePolicy.Decision bounce = tracker.onApplyWindowInsets(true, true, 1158, 1158, PHONE_H, 2033L);
        assertEquals(ImeResizePolicy.Action.DEFER, bounce.action);
        assertEquals(87L, bounce.deferDelayMs);
        assertEquals(0, tracker.appliedBottom());

        // 33 ms after that: inset settles back to 0 -> cancels pending 1158!
        ImeResizePolicy.Decision settled = tracker.onApplyWindowInsets(true, false, 0, 0, PHONE_H, 2066L);
        assertEquals(ImeResizePolicy.Action.IGNORE, settled.action);
        assertTrue(settled.cancelPending);
        assertFalse(tracker.hasPendingResize());
        assertEquals(0, tracker.appliedBottom());

        // Stale timer callback at t = 2120 does nothing.
        assertEquals(ImeResizePolicy.Action.IGNORE, tracker.onSettleTimeout(2120L).action);
        assertEquals(0, tracker.appliedBottom());
    }

    @Test
    public void cancelledAnimationRestoresFullHeightAfterOrAtSettleDeadline() {
        // Case A: cancelled after settle window (220 ms) -> immediate restore to 0.
        ImeResizePolicy.Tracker afterSettle = new ImeResizePolicy.Tracker();
        afterSettle.onAnimationPrepare(0L);
        assertEquals(
                ImeResizePolicy.Action.APPLY,
                afterSettle.onApplyWindowInsets(true, true, 1100, 1100, PHONE_H, 0L).action);
        afterSettle.onAnimationStart(true, 0, 1100, true, true, 1100, 0, PHONE_H, 2L);
        ImeResizePolicy.Decision cancelAfter =
                afterSettle.onAnimationEnd(true, true, false, 0, 0, PHONE_H, 220L);
        assertEquals(ImeResizePolicy.Action.APPLY, cancelAfter.action);
        assertEquals(0, cancelAfter.bottomInset);
        assertEquals(-1100, cancelAfter.deltaPx);
        assertEquals(ImeResizePolicy.Source.WINDOW_INSETS, cancelAfter.source);
        assertFalse(afterSettle.isAnimating());

        // Case B: cancelled inside settle window (50 ms) -> deferred to 120 ms, then restores 0.
        ImeResizePolicy.Tracker earlyCancel = new ImeResizePolicy.Tracker();
        earlyCancel.onAnimationPrepare(0L);
        assertEquals(
                ImeResizePolicy.Action.APPLY,
                earlyCancel.onApplyWindowInsets(true, true, 1100, 1100, PHONE_H, 0L).action);
        ImeResizePolicy.Decision cancelEarly =
                earlyCancel.onAnimationEnd(true, true, false, 0, 0, PHONE_H, 50L);
        assertEquals(ImeResizePolicy.Action.DEFER, cancelEarly.action);
        assertEquals(0, cancelEarly.candidateBottom);
        assertEquals(70L, cancelEarly.deferDelayMs);
        assertEquals(1100, earlyCancel.appliedBottom());

        ImeResizePolicy.Decision flushed = earlyCancel.onSettleTimeout(120L);
        assertEquals(ImeResizePolicy.Action.APPLY, flushed.action);
        assertEquals(0, flushed.bottomInset);
        assertEquals(-1100, flushed.deltaPx);
        assertEquals(0, earlyCancel.appliedBottom());
    }

    @Test
    public void legacyFallbackRemainsUnchangedAndFormatsLogLines() {
        ImeResizePolicy.Tracker tracker = new ImeResizePolicy.Tracker();

        // Initial zero insets do not lock out legacy fallback.
        assertEquals(
                ImeResizePolicy.Action.IGNORE,
                tracker.onApplyWindowInsets(true, false, 0, 0, TABLET_H, 100L).action);
        assertFalse(tracker.hasObservedImeInsets());

        // Open via legacy fallback applies immediately with src=legacy-fallback and t=-1.
        ImeResizePolicy.Decision open =
                tracker.onLegacyGlobalLayout(true, true, TABLET_H, TABLET_H - KEYBOARD_H, TABLET_H, 110L);
        assertEquals(ImeResizePolicy.Action.APPLY, open.action);
        assertEquals(KEYBOARD_H, open.bottomInset);
        assertEquals(ImeResizePolicy.Source.LEGACY_FALLBACK, open.source);
        assertEquals(-1L, open.elapsedSinceAnimStartMs);
        assertEquals(
                "ime-resize: 3200x1271 src=legacy-fallback delta=700 t=-1",
                open.formatLogLine(TABLET_W, TABLET_H - KEYBOARD_H));

        // Immediate close even 10 ms later (within 120 ms) is NOT deferred by legacy fallback.
        ImeResizePolicy.Decision close =
                tracker.onLegacyGlobalLayout(true, true, TABLET_H, TABLET_H, TABLET_H, 120L);
        assertEquals(ImeResizePolicy.Action.APPLY, close.action);
        assertEquals(0, close.bottomInset);
        assertEquals(-KEYBOARD_H, close.deltaPx);
        assertEquals(ImeResizePolicy.Source.LEGACY_FALLBACK, close.source);

        // Once an IME animation starts, legacy fallback yields with reason=animating.
        tracker.onAnimationPrepare(500L);
        ImeResizePolicy.Decision yielded =
                tracker.onLegacyGlobalLayout(true, true, TABLET_H, TABLET_H - KEYBOARD_H, TABLET_H, 510L);
        assertEquals(ImeResizePolicy.Action.IGNORE, yielded.action);
        assertEquals("animating", yielded.reason);
    }

    @Test
    public void configurationChangeClearsPendingDeferredResize() {
        ImeResizePolicy.Tracker tracker = new ImeResizePolicy.Tracker();

        tracker.onAnimationPrepare(0L);
        assertEquals(
                ImeResizePolicy.Action.APPLY,
                tracker.onApplyWindowInsets(true, true, 1100, 1100, PHONE_H, 0L).action);
        assertEquals(
                ImeResizePolicy.Action.DEFER,
                tracker.onApplyWindowInsets(true, true, 1180, 1180, PHONE_H, 40L).action);
        assertTrue(tracker.hasPendingResize());

        tracker.onConfigurationChanged();
        assertFalse(tracker.hasPendingResize());
        assertFalse(tracker.isAnimating());

        // Post-rotation inset applies immediately even within 120 ms of the pre-rotation resize.
        ImeResizePolicy.Decision postRotate =
                tracker.onApplyWindowInsets(true, false, 0, 0, PHONE_W, 60L);
        assertEquals(ImeResizePolicy.Action.APPLY, postRotate.action);
        assertEquals(0, postRotate.bottomInset);
    }

    @Test
    public void windowChangeGateDeduplicatesIdenticalActiveSizesAndResetsOnReconnect() {
        ImeResizePolicy.WindowChangeGate gate = new ImeResizePolicy.WindowChangeGate();

        // While disconnected, never caches so the first connected call always sends.
        assertTrue(gate.shouldSend(false, 1080, 2520, 120, "builtin"));
        assertTrue(gate.shouldSend(true, 1080, 2520, 120, "builtin"));

        // Duplicate geometry on active connection is suppressed.
        assertFalse(gate.shouldSend(true, 1080, 2520, 120, "builtin"));

        // Real height change passes through once, then dedupes again.
        assertTrue(gate.shouldSend(true, 1080, 1362, 120, "builtin"));
        assertFalse(gate.shouldSend(true, 1080, 1362, 120, "builtin"));

        // Surface destruction (0x0) resets cache so recreated surface sends again.
        assertTrue(gate.shouldSend(true, 0, 0, 120, "builtin"));
        assertTrue(gate.shouldSend(true, 1080, 1362, 120, "builtin"));

        // Explicit reconnect reset forces initial send.
        gate.reset();
        assertTrue(gate.shouldSend(true, 1080, 1362, 120, "builtin"));
    }

    // ---- Realistic inset sequence harness (baseline vs coalesced) ----

    @Test
    public void realisticInsetSequenceHarnessReducesDoubleAndBurstResizes() {
        HarnessResult baseline = runRealisticSequence(new ImeResizePolicy.Tracker(0, 0L));
        HarnessResult coalesced = runRealisticSequence(new ImeResizePolicy.Tracker());

        // Sequence 1 (open target 1100 -> settled 1096): baseline 2 resizes -> coalesced 1 resize.
        assertEquals(2, baseline.openWithDriftResizes);
        assertEquals(1, coalesced.openWithDriftResizes);

        // Sequence 2 (close 1100 -> 0 -> 33 ms bounce 1158 -> 66 ms back to 0):
        // baseline 3 resizes -> coalesced 1 resize.
        assertEquals(3, baseline.closeWithBounceResizes);
        assertEquals(1, coalesced.closeWithBounceResizes);

        // Sequence 3 (open 1100 -> rapid retarget 1150 @40ms -> 1180 @80ms -> settled 1176 @260ms):
        // baseline 4 resizes -> coalesced 2 resizes (1100 at start, 1180 at settle deadline).
        assertEquals(4, baseline.retargetBurstResizes);
        assertEquals(2, coalesced.retargetBurstResizes);

        // Sequence 4 (open 1100 -> cancelled @220ms settled 0):
        // both perform 2 resizes (1100 then 0) so desktop never wedges shrunk.
        assertEquals(2, baseline.cancelResizes);
        assertEquals(2, coalesced.cancelResizes);

        // Overall: 11 applied resizes reduced to 6 across the 4 realistic transitions.
        assertEquals(11, baseline.totalApplied);
        assertEquals(6, coalesced.totalApplied);
        assertTrue(coalesced.logs.contains("ime-resize: 1080x1420 src=anim-start delta=1100 t=0"));
        assertTrue(coalesced.logs.contains(
                "ime-resize: ignored 1080x1424 src=window-insets delta=-4 t=260 reason=opposite-within-tolerance"));
    }

    private static final class HarnessResult {
        int openWithDriftResizes;
        int closeWithBounceResizes;
        int retargetBurstResizes;
        int cancelResizes;
        int totalApplied;
        final List<String> logs = new ArrayList<>();
    }

    private static HarnessResult runRealisticSequence(ImeResizePolicy.Tracker tracker) {
        HarnessResult r = new HarnessResult();

        // 1. Open: start target 1100, onStart confirms 1100, onEnd settles at 1096 (-4 px).
        tracker.onAnimationPrepare(0L);
        r.openWithDriftResizes += recordDecision(r, tracker.onApplyWindowInsets(true, true, 1100, 1100, PHONE_H, 0L));
        r.openWithDriftResizes += recordDecision(r, tracker.onAnimationStart(true, 0, 1100, true, true, 1100, 0, PHONE_H, 2L));
        tracker.onAnimationProgress();
        r.openWithDriftResizes += recordDecision(r, tracker.onAnimationEnd(true, true, true, 1096, 0, PHONE_H, 260L));

        // 2. Close with 33 ms opposite-direction bounce (1100 -> 0 @1000, 1158 @1033, 0 @1066, settle @1120).
        tracker.onAnimationPrepare(1000L);
        r.closeWithBounceResizes += recordDecision(r, tracker.onApplyWindowInsets(true, false, 0, 0, PHONE_H, 1000L));
        r.closeWithBounceResizes += recordDecision(r, tracker.onAnimationStart(true, 0, 1096, true, false, 0, 0, PHONE_H, 1002L));
        r.closeWithBounceResizes += recordDecision(r, tracker.onApplyWindowInsets(true, true, 1158, 1158, PHONE_H, 1033L));
        r.closeWithBounceResizes += recordDecision(r, tracker.onApplyWindowInsets(true, false, 0, 0, PHONE_H, 1066L));
        if (tracker.hasPendingResize()) {
            r.closeWithBounceResizes += recordDecision(r, tracker.onSettleTimeout(tracker.pendingDueAtMs()));
        }
        r.closeWithBounceResizes += recordDecision(r, tracker.onAnimationEnd(true, true, false, 0, 0, PHONE_H, 1260L));

        // 3. Open + rapid retarget burst within settle window (1100 @2000, 1150 @2040, 1180 @2080,
        //    settle @2120, onEnd settled 1176 @2260).
        tracker.onAnimationPrepare(2000L);
        r.retargetBurstResizes += recordDecision(r, tracker.onApplyWindowInsets(true, true, 1100, 1100, PHONE_H, 2000L));
        r.retargetBurstResizes += recordDecision(r, tracker.onAnimationStart(true, 0, 1100, true, true, 1100, 0, PHONE_H, 2002L));
        r.retargetBurstResizes += recordDecision(r, tracker.onApplyWindowInsets(true, true, 1150, 1150, PHONE_H, 2040L));
        r.retargetBurstResizes += recordDecision(r, tracker.onApplyWindowInsets(true, true, 1180, 1180, PHONE_H, 2080L));
        if (tracker.hasPendingResize()) {
            r.retargetBurstResizes += recordDecision(r, tracker.onSettleTimeout(tracker.pendingDueAtMs()));
        }
        r.retargetBurstResizes += recordDecision(r, tracker.onAnimationEnd(true, true, true, 1176, 0, PHONE_H, 2260L));

        // Reset to closed cleanly before testing cancel.
        tracker.onApplyWindowInsets(true, false, 0, 0, PHONE_H, 3000L);

        // 4. Open 1100 @4000, cancelled mid-flight -> onEnd settled hidden @4220.
        tracker.onAnimationPrepare(4000L);
        r.cancelResizes += recordDecision(r, tracker.onApplyWindowInsets(true, true, 1100, 1100, PHONE_H, 4000L));
        r.cancelResizes += recordDecision(r, tracker.onAnimationStart(true, 0, 1100, true, true, 1100, 0, PHONE_H, 4002L));
        r.cancelResizes += recordDecision(r, tracker.onAnimationEnd(true, true, false, 0, 0, PHONE_H, 4220L));

        return r;
    }

    private static int recordDecision(HarnessResult result, ImeResizePolicy.Decision decision) {
        int heightForLog = (decision.action == ImeResizePolicy.Action.APPLY)
                ? ImeResizePolicy.targetSurfaceHeight(PHONE_H, decision.bottomInset)
                : ImeResizePolicy.targetSurfaceHeight(PHONE_H, decision.candidateBottom);
        result.logs.add(decision.formatLogLine(PHONE_W, heightForLog));
        if (decision.action == ImeResizePolicy.Action.APPLY) {
            result.totalApplied++;
            return 1;
        }
        return 0;
    }
}
