package com.termux.x11.input;

/** Optional embedding-host route for IME edits when X keycodes cannot represent composed text. */
public interface ImeEditSink {
    /** Queue one ordered edit. False rejects it; callers must not replay a possibly delivered edit. */
    boolean replace(int before, int after, String text);

    /** IME-generated navigation/editing key, separate from physical keyboard input. */
    boolean key(int androidKeyCode, boolean pressed);

    /** Drop queued composition when the user changes the input target. */
    void reset();
}
