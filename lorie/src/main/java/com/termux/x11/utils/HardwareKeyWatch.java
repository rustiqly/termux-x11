package com.termux.x11.utils;

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;

/**
 * When a real hardware keyboard last typed, for the host's "is the soft keyboard needed?" rule.
 *
 * Attachment is not use. Android's {@code Configuration.keyboard} says a keyboard is attached while
 * a Bluetooth pairing sits connected and idle, and a foldable's pogo keyboard can type without the
 * configuration naming anything at all — so the host decides on a key press, and this class is the
 * one place that records them.
 *
 * Every physical key that reaches the X server passes {@link MainActivity#handleKey}: from the
 * focused view ({@code LorieView.dispatchKeyEventPreIme}) and from the accessibility
 * {@link KeyInterceptor} while docked. Noting there means the reading covers exactly the keys the
 * desktop received, and never a synthesized one (the extra-keys bar sends its own through the
 * {@code InputConnection}, and those are the soft keyboard's text, not a hardware key).
 *
 * Power, volume, media and other system keys are excluded by
 * {@link DockedInput#isDesktopKeyboard}: holding volume-up must not convince the host that a
 * keyboard is in use.
 *
 * Pure static state, read from another class in this process (the host app's session service), so
 * there is nothing to register or unregister.
 */
public final class HardwareKeyWatch {
    /** {@link SystemClock#uptimeMillis()} of the last accepted key-down, 0 when none was seen. */
    private static volatile long lastKeyDownUptime = 0;

    private HardwareKeyWatch() {
    }

    /**
     * Whether one event is a hardware keyboard's key-down, from its raw fields.
     *
     * Split out of {@link #note} so the rule is testable on the JVM: a press counts once (a held
     * key repeats, and the first press already did the work), a release never counts, and the
     * device has to be a real alphabetic keyboard — a virtual one (the extra-keys bar, an IME) or
     * the phone's gpio volume keys are not typing on the desktop.
     */
    public static boolean counts(boolean virtual, int sources, int keyboardType, int action, int repeatCount) {
        return action == KeyEvent.ACTION_DOWN
                && repeatCount == 0
                && DockedInput.isDesktopKeyboard(virtual, sources, keyboardType);
    }

    /**
     * Records one event if it is a hardware keyboard's key-down. Safe to call for every key the
     * desktop handles: repeats, releases and non-keyboard devices change nothing.
     */
    public static void note(KeyEvent event) {
        if (event == null)
            return;
        InputDevice device = event.getDevice();
        if (device == null)
            return;
        if (!counts(device.isVirtual(), device.getSources(), device.getKeyboardType(),
                event.getAction(), event.getRepeatCount()))
            return;
        lastKeyDownUptime = SystemClock.uptimeMillis();
    }

    /** {@link SystemClock#uptimeMillis()} of the last hardware key-down, 0 when none was seen. */
    public static long lastKeyDownUptime() {
        return lastKeyDownUptime;
    }
}
