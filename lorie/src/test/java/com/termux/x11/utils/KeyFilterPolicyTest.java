package com.termux.x11.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Pure JVM tests for {@link KeyFilterPolicy}: verifies the active-window rule, the filter enable
 * rule, the delayed-disable deduplication/cancellation state machine, and the decision log format.
 */
public class KeyFilterPolicyTest {

    // ---- isWindowActive ----

    @Test
    public void focusedVisibleUnlockedWindowIsActive() {
        assertTrue(KeyFilterPolicy.isWindowActive(
                true, true, true, true, false, false, false));
    }

    @Test
    public void resumedVisibleWindowWithoutHasWindowFocusIsActiveUntilFocusIsLost() {
        // Covers the startup gap before onWindowFocusChanged(true) and OEM builds where
        // Activity.hasWindowFocus() stays false on the foreground desktop.
        assertTrue(KeyFilterPolicy.isWindowActive(
                true, false, true, true, false, false, false));
    }

    @Test
    public void directSurfaceInputKeepsResumedVisibleWindowActiveAfterSpuriousFocusLoss() {
        // Typing or tapping directly on LorieView proves the X surface is the interacting window.
        assertTrue(KeyFilterPolicy.isWindowActive(
                true, false, true, true, true, true, false));
    }

    @Test
    public void notificationShadeTurnsActiveOffImmediately() {
        // Pulling down the shade leaves the activity resumed and shown, but delivers
        // onWindowFocusChanged(false) (focusLost=true, directInput cleared).
        assertFalse(KeyFilterPolicy.isWindowActive(
                true, false, true, true, true, false, false));
    }

    @Test
    public void recentsOrPausedActivityTurnsActiveOffImmediately() {
        // Recents / permission dialog pauses the activity while it may still be visible on screen.
        assertFalse(KeyFilterPolicy.isWindowActive(
                true, false, false, true, false, true, false));
    }

    @Test
    public void backgroundedOrHiddenWindowTurnsActiveOff() {
        // Another app covering MainActivity or PiP mode sets visible=false.
        assertFalse(KeyFilterPolicy.isWindowActive(
                true, true, true, false, false, true, false));
    }

    @Test
    public void keyguardLockedAlwaysTurnsActiveOff() {
        // PIN entry on the lock screen must never be intercepted.
        assertFalse(KeyFilterPolicy.isWindowActive(
                true, true, true, true, false, true, true));
    }

    @Test
    public void finishingOrDestroyedActivityIsNeverActive() {
        assertFalse(KeyFilterPolicy.isWindowActive(
                false, true, true, true, false, true, false));
    }

    // ---- shouldEnable ----

    @Test
    public void enablesWhenWindowActiveDockedOrKeysHeld() {
        assertTrue(KeyFilterPolicy.shouldEnable(true, true, false, false));
        assertTrue(KeyFilterPolicy.shouldEnable(true, false, true, false));
        assertTrue(KeyFilterPolicy.shouldEnable(true, false, false, true));
        assertFalse(KeyFilterPolicy.shouldEnable(true, false, false, false));
    }

    @Test
    public void deadActivityNeverEnablesFilter() {
        assertFalse(KeyFilterPolicy.shouldEnable(false, true, true, true));
    }

    // ---- State machine: burst deduplication, cancellation, timeout ----

    @Test
    public void inactiveRechecksWhileOffAreNoops() {
        KeyFilterPolicy.State state = new KeyFilterPolicy.State();
        assertFalse(state.isEnabled());
        assertFalse(state.isDisablePending());

        for (int i = 0; i < 20; i++) {
            assertEquals(KeyFilterPolicy.Action.NOOP, state.recheck(false));
        }
        assertFalse(state.isEnabled());
        assertFalse(state.isDisablePending());
    }

    @Test
    public void enablesOnceAndStaysSilentOnRepeatedActiveRechecks() {
        KeyFilterPolicy.State state = new KeyFilterPolicy.State();

        assertEquals(KeyFilterPolicy.Action.ENABLE, state.recheck(true));
        assertTrue(state.isEnabled());
        assertFalse(state.isDisablePending());

        for (int i = 0; i < 20; i++) {
            assertEquals(KeyFilterPolicy.Action.NOOP, state.recheck(true));
        }
        assertTrue(state.isEnabled());
    }

    @Test
    public void burstOfInactiveRechecksSchedulesOnlyOneDelayedDisable() {
        KeyFilterPolicy.State state = new KeyFilterPolicy.State();
        assertEquals(KeyFilterPolicy.Action.ENABLE, state.recheck(true));

        // First inactive recheck schedules the 120 s safety disable.
        assertEquals(KeyFilterPolicy.Action.SCHEDULE_DISABLE, state.recheck(false));
        assertTrue(state.isEnabled());
        assertTrue(state.isDisablePending());

        // A burst of 46 rechecks during the grace period must not schedule redundant disables.
        for (int i = 0; i < 46; i++) {
            assertEquals(KeyFilterPolicy.Action.NOOP, state.recheck(false));
        }
        assertTrue(state.isEnabled());
        assertTrue(state.isDisablePending());

        // When the single timeout fires while still inactive, disable runs once.
        assertEquals(KeyFilterPolicy.Action.DISABLE, state.onDisableTimeout(false));
        assertFalse(state.isEnabled());
        assertFalse(state.isDisablePending());

        // Any duplicate timeout callback is ignored.
        assertEquals(KeyFilterPolicy.Action.NOOP, state.onDisableTimeout(false));
        assertFalse(state.isEnabled());
    }

    @Test
    public void returningActiveBeforeDelayCancelsPendingDisableEvenWhileAlreadyEnabled() {
        // Reproduces the bug where a transient focus loss posted a 120 s disable, focus returned
        // while enabled was still true, the old `shouldBeEnabled != s.enabled` check skipped
        // removeCallbacks, and 120 s later the timer killed the filter on the active desktop.
        KeyFilterPolicy.State state = new KeyFilterPolicy.State();
        assertEquals(KeyFilterPolicy.Action.ENABLE, state.recheck(true));
        assertEquals(KeyFilterPolicy.Action.SCHEDULE_DISABLE, state.recheck(false));
        assertTrue(state.isDisablePending());

        assertEquals(KeyFilterPolicy.Action.CANCEL_DISABLE, state.recheck(true));
        assertTrue(state.isEnabled());
        assertFalse(state.isDisablePending());

        // Even if a stale timeout runnable still ran, it must not disable the filter.
        assertEquals(KeyFilterPolicy.Action.NOOP, state.onDisableTimeout(false));
        assertTrue(state.isEnabled());
    }

    @Test
    public void timeoutDoesNotDisableIfWindowIsActiveAgainAtFireTime() {
        KeyFilterPolicy.State state = new KeyFilterPolicy.State();
        assertEquals(KeyFilterPolicy.Action.ENABLE, state.recheck(true));
        assertEquals(KeyFilterPolicy.Action.SCHEDULE_DISABLE, state.recheck(false));

        assertEquals(KeyFilterPolicy.Action.NOOP, state.onDisableTimeout(true));
        assertTrue(state.isEnabled());
        assertFalse(state.isDisablePending());
    }

    @Test
    public void fullLifecycleRoundTripAndReset() {
        KeyFilterPolicy.State state = new KeyFilterPolicy.State();

        assertEquals(KeyFilterPolicy.Action.ENABLE, state.recheck(true));
        assertEquals(KeyFilterPolicy.Action.SCHEDULE_DISABLE, state.recheck(false));
        assertEquals(KeyFilterPolicy.Action.DISABLE, state.onDisableTimeout(false));
        assertFalse(state.isEnabled());

        // Re-entering desktop re-enables immediately.
        assertEquals(KeyFilterPolicy.Action.ENABLE, state.recheck(true));
        assertTrue(state.isEnabled());

        // Service rebind resets state so the fresh service info gets configured again.
        state.reset();
        assertFalse(state.isEnabled());
        assertFalse(state.isDisablePending());
        assertEquals(KeyFilterPolicy.Action.ENABLE, state.recheck(true));
    }

    // ---- Inputs snapshot & log summary ----

    @Test
    public void inputsSummaryExposesEveryDecisionFlag() {
        KeyFilterPolicy.Inputs active = new KeyFilterPolicy.Inputs(
                true, false, true, true, false, true, false, false, false);
        assertTrue(active.windowActive());
        assertTrue(active.shouldEnable());
        assertEquals(
                "focus=false visible=true resumed=true focusLost=false input=true locked=false pressed=false docked=false",
                active.summary());

        KeyFilterPolicy.Inputs shade = new KeyFilterPolicy.Inputs(
                true, false, true, true, true, false, false, false, false);
        assertFalse(shade.windowActive());
        assertFalse(shade.shouldEnable());
        assertEquals(
                "focus=false visible=true resumed=true focusLost=true input=false locked=false pressed=false docked=false",
                shade.summary());
    }
}
