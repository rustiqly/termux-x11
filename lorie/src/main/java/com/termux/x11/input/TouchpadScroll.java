package com.termux.x11.input;

import android.annotation.SuppressLint;
import android.view.InputDevice;
import android.view.MotionEvent;

/**
 * Pure pointer-routing and two-finger scroll translation for hardware touchpads.
 *
 * Kept free of Android View/MotionEvent object calls so host JVM tests can exercise every
 * touchpad representation directly:
 * 1. ACTION_SCROLL (AXIS_VSCROLL / AXIS_HSCROLL) from SOURCE_MOUSE, SOURCE_MOUSE_RELATIVE,
 *    or SOURCE_TOUCHPAD.
 * 2. AOSP 14+ TouchpadInputMapper GestureConverter two-finger scroll: a single fake finger
 *    with CLASSIFICATION_TWO_FINGER_SWIPE carrying AXIS_GESTURE_SCROLL_X/Y_DISTANCE (with
 *    fake-finger X/Y deltas as a fallback if the gesture axes are zero).
 * 3. Raw two-pointer ACTION_MOVE (pointerCount == 2) on a touchpad/mouse source, tracking
 *    the two-pointer centroid and emitting wheel steps once past a small threshold.
 */
@SuppressLint("InlinedApi")
final class TouchpadScroll {

    /** Receiver for translated X11 wheel events (120 units = one wheel notch, positive = right/down). */
    interface WheelSink {
        void sendWheel(float scrollX, float scrollY);
    }

    /**
     * MotionEvent.CLASSIFICATION_MULTI_FINGER_SWIPE (three/four-finger touchpad swipe).
     * The constant is @hide in AOSP, so it is kept as a literal matching DockedPointer.
     */
    static final int CLASSIFICATION_MULTI_FINGER_SWIPE = 4;

    /**
     * Wheel units per pixel of touchpad scroll distance. Xlorie divides sendMouseWheelEvent
     * arguments by 120 per wheel notch (cmdentrypoint.c), so 1.0 makes 120 px = 1 notch and
     * a typical ~360 px swipe ~3 wheel notches (matching DockedPointer.TOUCHPAD_SCROLL_GAIN).
     */
    static final float SCROLL_SCALE = 1.0f;

    /**
     * Minimum accumulated wheel units before emitting a raw two-pointer ACTION_MOVE scroll step
     * (24 units = 0.2 wheel notches = 24 px of centroid travel). Filters micro-jitter during
     * two-finger taps while keeping real swipes smooth and responsive.
     */
    static final float TWO_FINGER_STEP_THRESHOLD = 24.0f;

    private boolean mInClassifiedSwipe = false;
    private float mLastSwipeX = 0f;
    private float mLastSwipeY = 0f;

    private boolean mInTwoFinger = false;
    private int mTwoFingerId0 = -1;
    private int mTwoFingerId1 = -1;
    private float mLastCentroidX = 0f;
    private float mLastCentroidY = 0f;
    private float mAccumX = 0f;
    private float mAccumY = 0f;
    // After a raw two-finger gesture lifts one finger, suppress cursor jumps from the brief
    // remaining single-finger ACTION_MOVE/ACTION_UP until the touch stream ends.
    private boolean mSuppressCursorUntilUp = false;

    // Newer Termux supports keyboard/touchpad combos that report only MOUSE
    // plus FINGER. Keep their tap gesture handler, but never steal wheel events
    // or an in-flight classified scroll stream from the hardware mouse path.
    boolean shouldDelegateLegacyFingerMouse(int source, int toolType, int action, int classification) {
        return isMouseSource(source) && !isTouchpadSource(source)
                && !isMouseRelativeSource(source)
                && toolType == MotionEvent.TOOL_TYPE_FINGER
                && action != MotionEvent.ACTION_SCROLL
                && classification == MotionEvent.CLASSIFICATION_NONE
                && !mInClassifiedSwipe && !mInTwoFinger && !mSuppressCursorUntilUp;
    }

    static boolean isTouchpadSource(int source) {
        return (source & InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD;
    }

    static boolean isMouseSource(int source) {
        return (source & InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE;
    }

    static boolean isMouseRelativeSource(int source) {
        return (source & InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE;
    }

    /**
     * Captured raw touchpad finger events (e.g. Samsung DeX captured touchpad or AOSP
     * TouchpadCapturedEventConverter) report touchpad-surface coordinates rather than screen
     * coordinates and stay on mTouchpadHandler (TrackpadInputStrategy + DeX button forwarding).
     * ACTION_SCROLL still routes to the mouse handler regardless of capture.
     */
    static boolean isCapturedRawTouchpad(boolean hasPointerCapture, int source, int toolType, int actionMasked) {
        return hasPointerCapture
                && toolType == MotionEvent.TOOL_TYPE_FINGER
                && isTouchpadSource(source)
                && !isMouseSource(source)
                && !isMouseRelativeSource(source)
                && actionMasked != MotionEvent.ACTION_SCROLL;
    }

    static boolean shouldDelegateToTouchpadHandler(boolean isDex, boolean hasPointerCapture,
                                                   int source, int toolType, int actionMasked) {
        return isDex || isCapturedRawTouchpad(hasPointerCapture, source, toolType, actionMasked);
    }

    /**
     * Routes hardware pointer events (mouse, relative mouse, and uncaptured or scrolling touchpad)
     * to HardwareMouseListener. Keeps the !isDex guard around all pointer sources and preserves
     * captured DeX touchpad handling.
     */
    static boolean shouldRouteToMouseHandler(boolean isDex, boolean hasPointerCapture,
                                             int source, int toolType, int actionMasked) {
        if (isDex || isCapturedRawTouchpad(hasPointerCapture, source, toolType, actionMasked))
            return false;
        return toolType == MotionEvent.TOOL_TYPE_MOUSE
                || isMouseSource(source)
                || isMouseRelativeSource(source)
                || isTouchpadSource(source);
    }

    /**
     * Inspects a pointer MotionEvent inside HardwareMouseListener.
     *
     * @return true if this event belongs to a touchpad scroll/pinch/multi-finger gesture (or the
     *         trailing lift after one) and cursor movement should be skipped; false for normal
     *         single-pointer motion/clicks.
     */
    boolean handleTouchpadGesture(int actionMasked, int classification, int pointerCount,
                                  int id0, float x0, float y0,
                                  int id1, float x1, float y1,
                                  float gestureScrollX, float gestureScrollY,
                                  WheelSink sink) {
        if (classification == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE) {
            resetTwoFinger();
            mSuppressCursorUntilUp = false;
            if (actionMasked == MotionEvent.ACTION_DOWN) {
                mInClassifiedSwipe = true;
                mLastSwipeX = x0;
                mLastSwipeY = y0;
            } else if (actionMasked == MotionEvent.ACTION_MOVE) {
                float dx = gestureScrollX * SCROLL_SCALE;
                float dy = gestureScrollY * SCROLL_SCALE;
                if (dx == 0f && dy == 0f && mInClassifiedSwipe) {
                    // Fallback if an OEM sets TWO_FINGER_SWIPE without filling
                    // AXIS_GESTURE_SCROLL_*_DISTANCE: fake-finger drag moves opposite scroll dir.
                    dx = (mLastSwipeX - x0) * SCROLL_SCALE;
                    dy = (mLastSwipeY - y0) * SCROLL_SCALE;
                }
                mInClassifiedSwipe = true;
                mLastSwipeX = x0;
                mLastSwipeY = y0;
                if (dx != 0f || dy != 0f)
                    sink.sendWheel(dx, dy);
            } else if (actionMasked == MotionEvent.ACTION_UP || actionMasked == MotionEvent.ACTION_CANCEL) {
                mInClassifiedSwipe = false;
            }
            return true;
        }

        mInClassifiedSwipe = false;

        if (classification == MotionEvent.CLASSIFICATION_PINCH
                || classification == CLASSIFICATION_MULTI_FINGER_SWIPE) {
            resetTwoFinger();
            mSuppressCursorUntilUp = false;
            return true;
        }

        if (pointerCount == 2) {
            float cx = 0.5f * (x0 + x1);
            float cy = 0.5f * (y0 + y1);
            if (actionMasked == MotionEvent.ACTION_POINTER_UP || actionMasked == MotionEvent.ACTION_CANCEL) {
                resetTwoFinger();
                mSuppressCursorUntilUp = (actionMasked == MotionEvent.ACTION_POINTER_UP);
                return true;
            }
            if (!mInTwoFinger || actionMasked == MotionEvent.ACTION_POINTER_DOWN
                    || !samePointerPair(id0, id1)) {
                mInTwoFinger = true;
                mTwoFingerId0 = id0;
                mTwoFingerId1 = id1;
                mLastCentroidX = cx;
                mLastCentroidY = cy;
                mAccumX = 0f;
                mAccumY = 0f;
                mSuppressCursorUntilUp = true;
                return true;
            }
            if (actionMasked == MotionEvent.ACTION_MOVE) {
                // Centroid moving up (cy < mLastCentroidY) scrolls down (positive wheel Y),
                // matching GestureDetector.onScroll and GestureConverter.
                mAccumX += (mLastCentroidX - cx) * SCROLL_SCALE;
                mAccumY += (mLastCentroidY - cy) * SCROLL_SCALE;
                mLastCentroidX = cx;
                mLastCentroidY = cy;

                float emitX = 0f;
                float emitY = 0f;
                if (Math.abs(mAccumX) >= TWO_FINGER_STEP_THRESHOLD) {
                    emitX = mAccumX;
                    mAccumX = 0f;
                }
                if (Math.abs(mAccumY) >= TWO_FINGER_STEP_THRESHOLD) {
                    emitY = mAccumY;
                    mAccumY = 0f;
                }
                if (emitX != 0f || emitY != 0f)
                    sink.sendWheel(emitX, emitY);
                return true;
            }
            return true;
        }

        if (pointerCount > 2) {
            resetTwoFinger();
            mSuppressCursorUntilUp = true;
            return true;
        }

        resetTwoFinger();
        if (mSuppressCursorUntilUp) {
            if (actionMasked == MotionEvent.ACTION_UP || actionMasked == MotionEvent.ACTION_CANCEL) {
                mSuppressCursorUntilUp = false;
                return true;
            }
            if (actionMasked == MotionEvent.ACTION_DOWN
                    || actionMasked == MotionEvent.ACTION_HOVER_ENTER
                    || actionMasked == MotionEvent.ACTION_HOVER_MOVE) {
                mSuppressCursorUntilUp = false;
                return false;
            }
            return true;
        }

        return false;
    }

    private boolean samePointerPair(int id0, int id1) {
        return (id0 == mTwoFingerId0 && id1 == mTwoFingerId1)
                || (id0 == mTwoFingerId1 && id1 == mTwoFingerId0);
    }

    private void resetTwoFinger() {
        mInTwoFinger = false;
        mTwoFingerId0 = -1;
        mTwoFingerId1 = -1;
        mAccumX = 0f;
        mAccumY = 0f;
    }
}
