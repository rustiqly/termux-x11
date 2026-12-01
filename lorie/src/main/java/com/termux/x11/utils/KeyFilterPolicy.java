package com.termux.x11.utils;

/**
 * Pure decision and transition rules for {@link KeyInterceptor}'s key-event filter
 * ({@code FLAG_REQUEST_FILTER_KEY_EVENTS}).
 *
 * <p>Why this exists: gating the filter solely on {@code Activity.hasWindowFocus()} left
 * {@code FLAG_REQUEST_FILTER_KEY_EVENTS} off whenever the window did not report focus (for
 * example after a transient focus loss, a HyperOS overlay quirk, or before the first focus
 * callback), and posting a 120 s delayed disable without deduplicating or cancelling when focus
 * returned produced bursts of redundant disables that turned the filter off while the user was
 * actively typing in the desktop.
 *
 * <p>Every method here takes plain primitives so JVM unit tests cover both the active-window rule
 * and the delayed-disable state machine without Android.
 */
public final class KeyFilterPolicy {
    /**
     * Delay before clearing {@code FLAG_REQUEST_FILTER_KEY_EVENTS} after the window becomes
     * inactive. Changing accessibility service info immediately cancels in-flight system gestures
     * (pulling down the notification shade or swiping up to recents), so the filter is only
     * removed after the window has stayed inactive for this grace window.
     */
    public static final long DISABLE_DELAY_MS = 120_000L;

    private KeyFilterPolicy() {
    }

    /**
     * Whether the X surface's window is currently the visible, interacting foreground window.
     *
     * <p>The desktop is active when the activity is alive, visible (started, shown on screen, not
     * in picture-in-picture) and unlocked, and any of the following holds:
     * <ol>
     *   <li>The window reports focus ({@code Activity#hasWindowFocus()}, decor/surface
     *       {@code hasWindowFocus()}, or the last {@code onWindowFocusChanged(true)} callback).</li>
     *   <li>The activity is resumed and has not received an explicit {@code onWindowFocusChanged(false)}
     *       since resuming (covers the startup window before the first focus callback and OEM
     *       builds where {@code hasWindowFocus()} lags or stays false on the resumed desktop).</li>
     *   <li>The activity is resumed and Android is actively delivering direct key-down or
     *       touch-down events to the X surface (typing or tapping in the guest proves this window
     *       is the interacting window even after a spurious focus-loss callback).</li>
     * </ol>
     *
     * <p>Losing the window turns this false immediately: pulling down the notification shade or
     * tapping the other half of split-screen fires {@code onWindowFocusChanged(false)} (setting
     * {@code focusLost=true} and clearing {@code directInput}), recents or another app pauses/stops
     * the activity ({@code resumed=false} / {@code visible=false}), and the keyguard sets
     * {@code keyguardLocked=true}.
     */
    public static boolean isWindowActive(
            boolean activityAlive,
            boolean windowFocus,
            boolean resumed,
            boolean visible,
            boolean focusLost,
            boolean directInput,
            boolean keyguardLocked) {
        if (!activityAlive || keyguardLocked || !visible) {
            return false;
        }
        if (windowFocus) {
            return true;
        }
        if (!resumed) {
            return false;
        }
        return !focusLost || directInput;
    }

    /**
     * Whether {@code FLAG_REQUEST_FILTER_KEY_EVENTS} should be kept enabled on the accessibility
     * service. Stays on while the desktop window is active, while docked on an external display
     * (r8), or while a previously intercepted key is still held down so its release reaches X.
     */
    public static boolean shouldEnable(
            boolean activityAlive,
            boolean windowActive,
            boolean hasPressedKeys,
            boolean docked) {
        return activityAlive && (windowActive || hasPressedKeys || docked);
    }

    /** Immutable snapshot of every input to the filter decision, plus structured log formatting. */
    public static final class Inputs {
        public final boolean activityAlive;
        public final boolean windowFocus;
        public final boolean resumed;
        public final boolean visible;
        public final boolean focusLost;
        public final boolean directInput;
        public final boolean keyguardLocked;
        public final boolean hasPressedKeys;
        public final boolean docked;

        public Inputs(
                boolean activityAlive,
                boolean windowFocus,
                boolean resumed,
                boolean visible,
                boolean focusLost,
                boolean directInput,
                boolean keyguardLocked,
                boolean hasPressedKeys,
                boolean docked) {
            this.activityAlive = activityAlive;
            this.windowFocus = windowFocus;
            this.resumed = resumed;
            this.visible = visible;
            this.focusLost = focusLost;
            this.directInput = directInput;
            this.keyguardLocked = keyguardLocked;
            this.hasPressedKeys = hasPressedKeys;
            this.docked = docked;
        }

        public boolean windowActive() {
            return isWindowActive(
                    activityAlive,
                    windowFocus,
                    resumed,
                    visible,
                    focusLost,
                    directInput,
                    keyguardLocked);
        }

        public boolean shouldEnable() {
            return KeyFilterPolicy.shouldEnable(
                    activityAlive,
                    windowActive(),
                    hasPressedKeys,
                    docked);
        }

        /** Key=value summary logged once per filter on/off transition. */
        public String summary() {
            return "focus=" + windowFocus
                    + " visible=" + visible
                    + " resumed=" + resumed
                    + " focusLost=" + focusLost
                    + " input=" + directInput
                    + " locked=" + keyguardLocked
                    + " pressed=" + hasPressedKeys
                    + " docked=" + docked;
        }
    }

    /** Side effect to apply after a state transition. */
    public enum Action {
        /** State unchanged (or already disabled / disable already pending). */
        NOOP,
        /** Cancel any pending disable, turn the key filter on, and log {@code input: filter on}. */
        ENABLE,
        /** Filter is still on and the pending delayed disable must be cancelled. */
        CANCEL_DISABLE,
        /** Post a single delayed disable after {@link #DISABLE_DELAY_MS}. */
        SCHEDULE_DISABLE,
        /** Turn the key filter off and log {@code input: filter off}. */
        DISABLE
    }

    /**
     * Tracks whether the key filter is currently enabled and whether a delayed disable is pending.
     *
     * <p>Guarantees:
     * <ul>
     *   <li>At most one delayed disable is scheduled per active-to-inactive transition, no matter
     *       how many {@code recheck()} calls arrive in a burst.</li>
     *   <li>Returning to active before the delay expires cancels the pending disable even though
     *       {@code enabled} is already true.</li>
     *   <li>A timeout firing after cancellation or after activity resumed is ignored.</li>
     * </ul>
     */
    public static final class State {
        private volatile boolean enabled = false;
        private boolean disablePending = false;

        public boolean isEnabled() {
            return enabled;
        }

        public boolean isDisablePending() {
            return disablePending;
        }

        /** Resets to the freshly-bound service state (filter off, no pending disable). */
        public void reset() {
            enabled = false;
            disablePending = false;
        }

        /** Evaluates one {@code recheck()} against {@code shouldEnable}. */
        public Action recheck(boolean shouldEnable) {
            if (shouldEnable) {
                if (!enabled) {
                    enabled = true;
                    disablePending = false;
                    return Action.ENABLE;
                }
                if (disablePending) {
                    disablePending = false;
                    return Action.CANCEL_DISABLE;
                }
                return Action.NOOP;
            }

            if (enabled) {
                if (!disablePending) {
                    disablePending = true;
                    return Action.SCHEDULE_DISABLE;
                }
                return Action.NOOP;
            }

            if (disablePending) {
                disablePending = false;
                return Action.CANCEL_DISABLE;
            }
            return Action.NOOP;
        }

        /**
         * Evaluates the delayed-disable timer firing against the live {@code shouldEnableNow}
         * reading. Only disables if the timer was still pending, the filter is still on, and the
         * window is still inactive.
         */
        public Action onDisableTimeout(boolean shouldEnableNow) {
            if (!disablePending) {
                return Action.NOOP;
            }
            disablePending = false;
            if (!enabled || shouldEnableNow) {
                return Action.NOOP;
            }
            enabled = false;
            return Action.DISABLE;
        }
    }
}
