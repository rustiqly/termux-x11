package com.termux.x11.utils;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.view.InputDevice;
import android.view.KeyEvent;

import org.junit.Test;

/**
 * The hardware-key filter behind the host's "does a real keyboard need the soft one?" rule:
 * one accepted key-down, nothing else. Field values are passed as primitives so the rule runs on
 * the JVM — the class under test never touches an Android object here.
 */
public class HardwareKeyWatchTest {
    private static final int ALPHABETIC = InputDevice.KEYBOARD_TYPE_ALPHABETIC;
    private static final int KEYBOARD = InputDevice.SOURCE_KEYBOARD;

    private static boolean counts(int action, int repeatCount, boolean virtual, int sources, int keyboardType) {
        return HardwareKeyWatch.counts(virtual, sources, keyboardType, action, repeatCount);
    }

    @Test
    public void acceptsAKeyDownFromARealKeyboard() {
        assertTrue(counts(KeyEvent.ACTION_DOWN, 0, false, KEYBOARD, ALPHABETIC));
    }

    @Test
    public void ignoresARelease() {
        assertFalse(counts(KeyEvent.ACTION_UP, 0, false, KEYBOARD, ALPHABETIC));
    }

    @Test
    public void ignoresARepeatOfAHeldKey() {
        assertFalse(counts(KeyEvent.ACTION_DOWN, 1, false, KEYBOARD, ALPHABETIC));
    }

    @Test
    public void ignoresAVirtualKeyboard() {
        // The extra-keys bar and an IME send key events too; they are not a physical keyboard.
        assertFalse(counts(KeyEvent.ACTION_DOWN, 0, true, KEYBOARD, ALPHABETIC));
    }

    @Test
    public void ignoresADeviceThatIsNotAnAlphabeticKeyboard() {
        // The phone's own volume and power buttons report a keyboard source with no letters.
        assertFalse(counts(KeyEvent.ACTION_DOWN, 0, false, KEYBOARD, InputDevice.KEYBOARD_TYPE_NONE));
        // A mouse synthesizes side-button keys; it is not a keyboard either.
        assertFalse(counts(KeyEvent.ACTION_DOWN, 0, false, InputDevice.SOURCE_MOUSE, ALPHABETIC));
    }
}
