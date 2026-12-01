package com.termux.x11.input;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.view.InputDevice;
import android.view.MotionEvent;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure JVM tests for hardware touchpad pointer routing and two-finger scroll translation.
 */
public class TouchpadScrollTest {

    private static final int SRC_TOUCHSCREEN = InputDevice.SOURCE_TOUCHSCREEN;
    private static final int SRC_MOUSE = InputDevice.SOURCE_MOUSE;
    private static final int SRC_MOUSE_REL = InputDevice.SOURCE_MOUSE_RELATIVE;
    private static final int SRC_TOUCHPAD = InputDevice.SOURCE_TOUCHPAD;
    private static final int FINGER = MotionEvent.TOOL_TYPE_FINGER;
    private static final int MOUSE = MotionEvent.TOOL_TYPE_MOUSE;
    private static final int UNKNOWN = MotionEvent.TOOL_TYPE_UNKNOWN;
    private static final int CLS_NONE = MotionEvent.CLASSIFICATION_NONE;
    private static final int CLS_TWO_FINGER = MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE;
    private static final int CLS_MULTI_FINGER = TouchpadScroll.CLASSIFICATION_MULTI_FINGER_SWIPE;
    private static final int CLS_PINCH = MotionEvent.CLASSIFICATION_PINCH;

    private static final class Recorder implements TouchpadScroll.WheelSink {
        final List<float[]> events = new ArrayList<>();

        @Override
        public void sendWheel(float scrollX, float scrollY) {
            events.add(new float[]{scrollX, scrollY});
        }

        float totalX() {
            float sum = 0f;
            for (float[] e : events) sum += e[0];
            return sum;
        }

        float totalY() {
            float sum = 0f;
            for (float[] e : events) sum += e[1];
            return sum;
        }
    }

    @Test
    public void legacyFingerMouseKeepsTapsButNotClassifiedScrollOrWheel() {
        TouchpadScroll scroll = new TouchpadScroll();
        Recorder sink = new Recorder();
        assertTrue(scroll.shouldDelegateLegacyFingerMouse(SRC_MOUSE, FINGER,
                MotionEvent.ACTION_DOWN, MotionEvent.CLASSIFICATION_NONE));
        assertFalse(scroll.shouldDelegateLegacyFingerMouse(SRC_MOUSE | SRC_TOUCHPAD, FINGER,
                MotionEvent.ACTION_MOVE, MotionEvent.CLASSIFICATION_NONE));
        assertFalse(scroll.shouldDelegateLegacyFingerMouse(SRC_MOUSE, FINGER,
                MotionEvent.ACTION_SCROLL, MotionEvent.CLASSIFICATION_NONE));
        assertFalse(scroll.shouldDelegateLegacyFingerMouse(SRC_MOUSE, FINGER,
                MotionEvent.ACTION_MOVE, CLS_TWO_FINGER));
        scroll.handleTouchpadGesture(MotionEvent.ACTION_MOVE, CLS_TWO_FINGER, 1,
                0, 10, 10, -1, 0, 0, 5, 5, sink);
        assertFalse(scroll.shouldDelegateLegacyFingerMouse(SRC_MOUSE, FINGER,
                MotionEvent.ACTION_UP, MotionEvent.CLASSIFICATION_NONE));
        scroll.handleTouchpadGesture(MotionEvent.ACTION_UP, MotionEvent.CLASSIFICATION_NONE, 1,
                0, 10, 10, -1, 0, 0, 0, 0, sink);
        assertTrue(scroll.shouldDelegateLegacyFingerMouse(SRC_MOUSE, FINGER,
                MotionEvent.ACTION_DOWN, MotionEvent.CLASSIFICATION_NONE));
    }

    // --- Routing rules ---

    @Test
    public void routesUncapturedTouchpadToMouseHandlerForAnyToolType() {
        assertTrue(TouchpadScroll.shouldRouteToMouseHandler(false, false, SRC_TOUCHPAD, FINGER, MotionEvent.ACTION_MOVE));
        assertTrue(TouchpadScroll.shouldRouteToMouseHandler(false, false, SRC_TOUCHPAD, MOUSE, MotionEvent.ACTION_HOVER_MOVE));
        assertTrue(TouchpadScroll.shouldRouteToMouseHandler(false, false, SRC_TOUCHPAD, UNKNOWN, MotionEvent.ACTION_SCROLL));
        assertTrue(TouchpadScroll.shouldRouteToMouseHandler(false, false, SRC_MOUSE | SRC_TOUCHPAD, FINGER, MotionEvent.ACTION_MOVE));

        assertFalse(TouchpadScroll.shouldDelegateToTouchpadHandler(false, false, SRC_TOUCHPAD, FINGER, MotionEvent.ACTION_MOVE));
        assertFalse(TouchpadScroll.shouldDelegateToTouchpadHandler(false, false, SRC_MOUSE | SRC_TOUCHPAD, FINGER, MotionEvent.ACTION_MOVE));
    }

    @Test
    public void letsTouchpadActionScrollThroughMouseHandlerEvenWhenCaptured() {
        assertTrue(TouchpadScroll.shouldRouteToMouseHandler(false, true, SRC_TOUCHPAD, FINGER, MotionEvent.ACTION_SCROLL));
        assertTrue(TouchpadScroll.shouldRouteToMouseHandler(false, true, SRC_TOUCHPAD, UNKNOWN, MotionEvent.ACTION_SCROLL));
        assertFalse(TouchpadScroll.shouldDelegateToTouchpadHandler(false, true, SRC_TOUCHPAD, FINGER, MotionEvent.ACTION_SCROLL));
    }

    @Test
    public void preservesCapturedRawTouchpadAndDexDelegation() {
        // DeX non-captured touchpad must stay out of the mouse handler even if SOURCE_MOUSE_RELATIVE
        // were set alongside it (fixes the original operator-precedence bug).
        assertTrue(TouchpadScroll.shouldDelegateToTouchpadHandler(true, false, SRC_MOUSE | SRC_TOUCHSCREEN, FINGER, MotionEvent.ACTION_MOVE));
        assertFalse(TouchpadScroll.shouldRouteToMouseHandler(true, false, SRC_MOUSE | SRC_TOUCHSCREEN, FINGER, MotionEvent.ACTION_MOVE));
        assertFalse(TouchpadScroll.shouldRouteToMouseHandler(true, false, SRC_MOUSE | SRC_MOUSE_REL | SRC_TOUCHSCREEN, FINGER, MotionEvent.ACTION_MOVE));

        // DeX captured touchpad (raw SOURCE_TOUCHPAD finger events under pointer capture)
        // stays on mTouchpadHandler so its TrackpadInputStrategy + physical click buttons work.
        assertTrue(TouchpadScroll.shouldDelegateToTouchpadHandler(false, true, SRC_TOUCHPAD, FINGER, MotionEvent.ACTION_MOVE));
        assertFalse(TouchpadScroll.shouldRouteToMouseHandler(false, true, SRC_TOUCHPAD, FINGER, MotionEvent.ACTION_MOVE));
    }

    @Test
    public void preservesMouseAndDirectTouchRouting() {
        // Plain mouse (absolute and captured relative)
        assertTrue(TouchpadScroll.shouldRouteToMouseHandler(false, false, SRC_MOUSE, MOUSE, MotionEvent.ACTION_HOVER_MOVE));
        assertTrue(TouchpadScroll.shouldRouteToMouseHandler(false, false, SRC_MOUSE, FINGER, MotionEvent.ACTION_MOVE));
        assertTrue(TouchpadScroll.shouldRouteToMouseHandler(false, true, SRC_MOUSE_REL, MOUSE, MotionEvent.ACTION_MOVE));
        assertTrue(TouchpadScroll.shouldRouteToMouseHandler(false, true, SRC_MOUSE_REL, MOUSE, MotionEvent.ACTION_SCROLL));

        // Direct touchscreen finger stays on the touchscreen branch
        assertFalse(TouchpadScroll.shouldRouteToMouseHandler(false, false, SRC_TOUCHSCREEN, FINGER, MotionEvent.ACTION_DOWN));
        assertFalse(TouchpadScroll.shouldRouteToMouseHandler(false, false, SRC_TOUCHSCREEN, FINGER, MotionEvent.ACTION_MOVE));
        assertFalse(TouchpadScroll.shouldDelegateToTouchpadHandler(false, false, SRC_TOUCHSCREEN, FINGER, MotionEvent.ACTION_MOVE));
    }

    // --- AOSP CLASSIFICATION_TWO_FINGER_SWIPE ---

    @Test
    public void translatesClassifiedTwoFingerSwipeGestureAxesIntoWheel() {
        TouchpadScroll scroll = new TouchpadScroll();
        Recorder rec = new Recorder();

        assertTrue(scroll.handleTouchpadGesture(MotionEvent.ACTION_DOWN, CLS_TWO_FINGER, 1,
                0, 500f, 500f, -1, 0f, 0f, 0f, 0f, rec));
        assertTrue(scroll.handleTouchpadGesture(MotionEvent.ACTION_MOVE, CLS_TWO_FINGER, 1,
                0, 500f, 380f, -1, 0f, 0f, 0f, 120f, rec));
        assertTrue(scroll.handleTouchpadGesture(MotionEvent.ACTION_MOVE, CLS_TWO_FINGER, 1,
                0, 480f, 140f, -1, 0f, 0f, -20f, 240f, rec));
        assertTrue(scroll.handleTouchpadGesture(MotionEvent.ACTION_UP, CLS_TWO_FINGER, 1,
                0, 480f, 140f, -1, 0f, 0f, 0f, 0f, rec));

        assertEquals(2, rec.events.size());
        assertEquals(-20f, rec.totalX(), 0.001f);
        assertEquals(360f, rec.totalY(), 0.001f); // 3 wheel notches at 120 units/notch

        // Subsequent normal hover resumes cursor movement
        assertFalse(scroll.handleTouchpadGesture(MotionEvent.ACTION_HOVER_MOVE, CLS_NONE, 1,
                0, 500f, 500f, -1, 0f, 0f, 0f, 0f, rec));
    }

    @Test
    public void fallsBackToFakeFingerDeltaWhenClassifiedSwipeHasZeroGestureAxes() {
        TouchpadScroll scroll = new TouchpadScroll();
        Recorder rec = new Recorder();

        assertTrue(scroll.handleTouchpadGesture(MotionEvent.ACTION_DOWN, CLS_TWO_FINGER, 1,
                0, 400f, 600f, -1, 0f, 0f, 0f, 0f, rec));
        assertTrue(scroll.handleTouchpadGesture(MotionEvent.ACTION_MOVE, CLS_TWO_FINGER, 1,
                0, 390f, 480f, -1, 0f, 0f, 0f, 0f, rec));
        assertTrue(scroll.handleTouchpadGesture(MotionEvent.ACTION_UP, CLS_TWO_FINGER, 1,
                0, 390f, 480f, -1, 0f, 0f, 0f, 0f, rec));

        assertEquals(1, rec.events.size());
        assertEquals(10f, rec.events.get(0)[0], 0.001f);
        assertEquals(120f, rec.events.get(0)[1], 0.001f);
    }

    @Test
    public void suppressesPinchAndMultiFingerSwipesWithoutEmittingWheel() {
        TouchpadScroll scroll = new TouchpadScroll();
        Recorder rec = new Recorder();

        assertTrue(scroll.handleTouchpadGesture(MotionEvent.ACTION_MOVE, CLS_PINCH, 2,
                0, 400f, 500f, 1, 600f, 500f, 0f, 0f, rec));
        assertTrue(scroll.handleTouchpadGesture(MotionEvent.ACTION_MOVE, CLS_MULTI_FINGER, 3,
                0, 400f, 500f, 1, 500f, 500f, 0f, 0f, rec));

        assertTrue(rec.events.isEmpty());
    }

    // --- Raw two-pointer ACTION_MOVE fallback ---

    @Test
    public void rawTwoFingerSwipeEmitsAboutThreeNotchesAndIgnoresSmallJitter() {
        TouchpadScroll scroll = new TouchpadScroll();
        Recorder rec = new Recorder();

        // Anchor two fingers
        assertTrue(scroll.handleTouchpadGesture(MotionEvent.ACTION_POINTER_DOWN, CLS_NONE, 2,
                0, 400f, 600f, 1, 500f, 600f, 0f, 0f, rec));
        // Small jitter below threshold (10 px) emits nothing
        assertTrue(scroll.handleTouchpadGesture(MotionEvent.ACTION_MOVE, CLS_NONE, 2,
                0, 400f, 590f, 1, 500f, 590f, 0f, 0f, rec));
        assertTrue(rec.events.isEmpty());

        // Continue swiping up to 360 px total travel (in 35 px increments after initial 10 px)
        float y = 590f;
        for (int i = 0; i < 10; i++) {
            y -= 35f;
            assertTrue(scroll.handleTouchpadGesture(MotionEvent.ACTION_MOVE, CLS_NONE, 2,
                    0, 400f, y, 1, 500f, y, 0f, 0f, rec));
        }

        // 360 px total -> 360 wheel units = 3 wheel notches
        assertEquals(360f, rec.totalY(), 0.001f);
        assertEquals(0f, rec.totalX(), 0.001f);

        // Lifting second finger suppresses trailing 1-finger move and UP, then resumes on hover
        assertTrue(scroll.handleTouchpadGesture(MotionEvent.ACTION_POINTER_UP, CLS_NONE, 2,
                0, 400f, y, 1, 500f, y, 0f, 0f, rec));
        assertTrue(scroll.handleTouchpadGesture(MotionEvent.ACTION_MOVE, CLS_NONE, 1,
                0, 405f, y - 2f, -1, 0f, 0f, 0f, 0f, rec));
        assertTrue(scroll.handleTouchpadGesture(MotionEvent.ACTION_UP, CLS_NONE, 1,
                0, 405f, y - 2f, -1, 0f, 0f, 0f, 0f, rec));
        assertFalse(scroll.handleTouchpadGesture(MotionEvent.ACTION_HOVER_MOVE, CLS_NONE, 1,
                0, 410f, y, -1, 0f, 0f, 0f, 0f, rec));
    }

    @Test
    public void rawTwoFingerSwipeHandlesHorizontalReversedDirectionAndSwappedPointerOrder() {
        TouchpadScroll scroll = new TouchpadScroll();
        Recorder rec = new Recorder();

        // Starts straight with ACTION_MOVE (no preceding ACTION_POINTER_DOWN): anchors cleanly
        assertTrue(scroll.handleTouchpadGesture(MotionEvent.ACTION_MOVE, CLS_NONE, 2,
                10, 500f, 500f, 11, 600f, 500f, 0f, 0f, rec));
        assertTrue(rec.events.isEmpty());

        // Same pointer IDs reported in swapped order (11, 10), moving down + right by (60, 120)
        assertTrue(scroll.handleTouchpadGesture(MotionEvent.ACTION_MOVE, CLS_NONE, 2,
                11, 660f, 620f, 10, 560f, 620f, 0f, 0f, rec));

        assertEquals(1, rec.events.size());
        assertEquals(-60f, rec.events.get(0)[0], 0.001f);
        assertEquals(-120f, rec.events.get(0)[1], 0.001f);
    }

    @Test
    public void plainSinglePointerMouseEventsPassThroughForNormalCursorMove() {
        TouchpadScroll scroll = new TouchpadScroll();
        Recorder rec = new Recorder();

        assertFalse(scroll.handleTouchpadGesture(MotionEvent.ACTION_HOVER_MOVE, CLS_NONE, 1,
                0, 100f, 200f, -1, 0f, 0f, 0f, 0f, rec));
        assertFalse(scroll.handleTouchpadGesture(MotionEvent.ACTION_DOWN, CLS_NONE, 1,
                0, 100f, 200f, -1, 0f, 0f, 0f, 0f, rec));
        assertFalse(scroll.handleTouchpadGesture(MotionEvent.ACTION_MOVE, CLS_NONE, 1,
                0, 120f, 220f, -1, 0f, 0f, 0f, 0f, rec));
        assertFalse(scroll.handleTouchpadGesture(MotionEvent.ACTION_UP, CLS_NONE, 1,
                0, 120f, 220f, -1, 0f, 0f, 0f, 0f, rec));
        assertTrue(rec.events.isEmpty());
    }
}
