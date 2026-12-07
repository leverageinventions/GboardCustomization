package com.custom.gboard.extension;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Resources;
import android.inputmethodservice.InputMethodService;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.widget.AbsListView;
import android.widget.HorizontalScrollView;
import android.widget.ScrollView;
import android.widget.TextView;
import java.lang.ref.WeakReference;
import java.util.Locale;

public final class SwipeSelectionHelper {

    /**************************************************************************
     *                        CONFIGURATION CONSTANTS                         *
     **************************************************************************/

    // Horizontal SwipeSelection Pro defaults (18 dp deadzone, 9 dp per char, linear).
    private static final float HORIZONTAL_DEADZONE_DP = 18.0f;
    private static final float HORIZONTAL_STEP_DP = 9.0f;

    // Vertical proportional defaults (18 dp deadzone, 18 dp per line, strict 1.4x cone).
    private static final float VERTICAL_DEADZONE_DP = 18.0f;
    private static final float VERTICAL_STEP_DP = 18.0f;
    private static final float VERTICAL_AXIS_RATIO = 1.4f;

    // Include Spacebar in SwipeSelection cursor control.
    private static final boolean INCLUDE_SPACEBAR = true;

    // Suppress Gboard's Spacebar long-press ("Change keyboard" picker dialog).
    private static final boolean DISABLE_SPACEBAR_LONG_PRESS = true;

    // Maximum duration (ms) for a Spacebar touch to still count as a normal tap.
    private static final long SPACEBAR_MAX_TAP_MS = 350L;

    // Minimum keyboard height (dp) to skip header/suggestion strip views.
    private static final float MIN_KEYBOARD_HEIGHT_DP = 120.0f;

    // Guard against hijacking long-press popups (A-Z shortcuts) and Delete hold-repeat.
    private static final long LONG_PRESS_GUARD_MS = 220L;

    // Delay before flushing buffered Shift down event for long-press Caps Lock.
    private static final long SHIFT_HOLD_DELAY_MS = 300L;

    /**************************************************************************
     *                          INTERNAL STATE                                *
     **************************************************************************/

    private static final int STATE_IDLE = 0;
    private static final int STATE_PENDING = 1;
    private static final int STATE_MOVING_CURSOR = 2;
    private static final int STATE_SELECTING_FROM_SHIFT = 3;
    private static final int STATE_SELECTING_FROM_DELETE = 4;
    private static final int STATE_PASSTHROUGH = 5;

    private static final int AXIS_NONE = 0;
    private static final int AXIS_HORIZONTAL = 1;
    private static final int AXIS_VERTICAL = 2;

    private static final int KEY_IGNORED = 0;
    private static final int KEY_CURSOR = 1;
    private static final int KEY_SHIFT = 2;
    private static final int KEY_DELETE = 3;
    private static final int KEY_SPACEBAR = 4;

    private static final int[] TEMP_LOC = new int[2];

    private static WeakReference<InputMethodService> activeServiceRef = new WeakReference<>(null);
    private static WeakReference<ViewGroup> activeViewRef = new WeakReference<>(null);

    private static int state = STATE_IDLE;
    private static int activeAxis = AXIS_NONE;
    private static int initialKeyType = KEY_IGNORED;
    private static int activePointerId = MotionEvent.INVALID_POINTER_ID;

    private static float downX = 0f;
    private static float downY = 0f;
    private static float lastStepX = 0f;
    private static float lastStepY = 0f;
    private static float horizontalDeadZonePx = 0f;
    private static float horizontalStepPx = 0f;
    private static float verticalDeadZonePx = 0f;
    private static float verticalStepPx = 0f;
    private static long downTimeMs = 0L;

    // Re-entrancy guard when replaying synthetic events to SoftKeyboardView.
    private static boolean isReplayingEvent = false;

    // Buffered ACTION_DOWN for Shift (caps-lock safe) and Spacebar (long-press blocker).
    private static MotionEvent bufferedDown = null;
    private static Runnable pendingShiftHoldRunnable = null;

    // Granular horizontal selection tracking (anchor stays fixed, focus moves per step).
    private static boolean useExactSelectionRange = false;
    private static int selectionAnchor = 0;
    private static int selectionFocus = 0;
    private static int selectionTextLength = 0;

    private SwipeSelectionHelper() {
    }

    /**************************************************************************
     *                       LIFECYCLE ENTRY POINTS                           *
     **************************************************************************/

    public static void setActiveService(InputMethodService service) {
        if (service != null) {
            activeServiceRef = new WeakReference<>(service);
        }
        resetState();
    }

    public static void resetState() {
        cancelPendingShiftHold();
        recycleBufferedDown();
        state = STATE_IDLE;
        activeAxis = AXIS_NONE;
        initialKeyType = KEY_IGNORED;
        activePointerId = MotionEvent.INVALID_POINTER_ID;
        useExactSelectionRange = false;
        activeViewRef = new WeakReference<>(null);
    }

    /**************************************************************************
     *                      TOUCH INTERCEPTION ENGINE                         *
     **************************************************************************/

    public static boolean onDispatchTouchEvent(ViewGroup keyboardView, MotionEvent event) {
        if (isReplayingEvent || keyboardView == null || event == null) {
            return false;
        }

        final int action = event.getActionMasked();

        if (action == MotionEvent.ACTION_DOWN) {
            return handleActionDown(keyboardView, event);
        }

        if (state == STATE_IDLE || state == STATE_PASSTHROUGH) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                resetState();
            }
            return false;
        }

        // Multi-touch while pending: flush buffered Shift or quick Spacebar tap, then pass through.
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            if (state == STATE_PENDING) {
                if (initialKeyType == KEY_SPACEBAR
                        && (event.getEventTime() - downTimeMs) >= SPACEBAR_MAX_TAP_MS) {
                    // Long-held Spacebar: drop buffered down so picker never opens.
                    dropBufferedDownAndPassthrough();
                } else {
                    flushBufferedDownAndPassthrough(keyboardView);
                }
                return false;
            }
            return isSwipeActive();
        }

        if (action == MotionEvent.ACTION_MOVE) {
            return handleActionMove(keyboardView, event);
        }

        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            return handleActionEnd(keyboardView, event, action);
        }

        return isSwipeActive();
    }

    private static boolean handleActionDown(ViewGroup keyboardView, MotionEvent event) {
        resetState();

        // Ignore non-keyboard strips (toolbar, suggestion bar) by height.
        if (keyboardView.getHeight() < dpToPx(keyboardView, MIN_KEYBOARD_HEIGHT_DP)) {
            state = STATE_PASSTHROUGH;
            return false;
        }

        // Require an active InputConnection before intercepting anything.
        if (resolveInputConnection(keyboardView) == null) {
            state = STATE_PASSTHROUGH;
            return false;
        }

        int keyType = classifyTouchedKey(keyboardView, event);
        if (keyType == KEY_IGNORED) {
            state = STATE_PASSTHROUGH;
            return false;
        }

        if (keyType == KEY_SPACEBAR && !INCLUDE_SPACEBAR && !DISABLE_SPACEBAR_LONG_PRESS) {
            state = STATE_PASSTHROUGH;
            return false;
        }

        activeViewRef = new WeakReference<>(keyboardView);
        initialKeyType = keyType;
        activePointerId = event.getPointerId(0);
        downX = event.getX();
        downY = event.getY();
        lastStepX = downX;
        lastStepY = downY;
        downTimeMs = event.getEventTime();
        horizontalDeadZonePx = dpToPx(keyboardView, HORIZONTAL_DEADZONE_DP);
        horizontalStepPx = dpToPx(keyboardView, HORIZONTAL_STEP_DP);
        verticalDeadZonePx = dpToPx(keyboardView, VERTICAL_DEADZONE_DP);
        verticalStepPx = dpToPx(keyboardView, VERTICAL_STEP_DP);
        activeAxis = AXIS_NONE;
        state = STATE_PENDING;

        // Buffer ACTION_DOWN on Shift (with hold timer for Caps Lock).
        if (keyType == KEY_SHIFT) {
            bufferedDown = MotionEvent.obtain(event);
            scheduleShiftHoldFlush(keyboardView);
            return true;
        }

        // Buffer ACTION_DOWN on Spacebar (without hold timer) to block keyboard-picker popup.
        if (keyType == KEY_SPACEBAR && DISABLE_SPACEBAR_LONG_PRESS) {
            bufferedDown = MotionEvent.obtain(event);
            return true;
        }

        // Letters, Delete, and unbuffered Spacebar pass ACTION_DOWN immediately (0 ms latency).
        return false;
    }

    private static boolean handleActionMove(ViewGroup keyboardView, MotionEvent event) {
        int pointerIndex = event.findPointerIndex(activePointerId);
        if (pointerIndex < 0) {
            return isSwipeActive();
        }

        float currentX = event.getX(pointerIndex);
        float currentY = event.getY(pointerIndex);

        if (state == STATE_PENDING) {
            // Yield to Gboard long-press popups (A-Z) and native Delete hold-to-repeat.
            if (bufferedDown == null
                    && (event.getEventTime() - downTimeMs) > LONG_PRESS_GUARD_MS) {
                state = STATE_PASSTHROUGH;
                return false;
            }

            // If Spacebar swipe is disabled (only blocking long-press), keep swallowing moves.
            if (initialKeyType == KEY_SPACEBAR && !INCLUDE_SPACEBAR) {
                return bufferedDown != null;
            }

            float dx = currentX - downX;
            float dy = currentY - downY;
            float absDx = Math.abs(dx);
            float absDy = Math.abs(dy);

            // 1. Horizontal lock (18 dp, horizontal dominant).
            if (absDx >= horizontalDeadZonePx && absDx >= absDy) {
                activateSwipe(keyboardView, event, currentX, currentY, AXIS_HORIZONTAL, dx);
                return true;
            }

            // 2. Strict vertical lock (18 dp, |dy| > |dx| * 1.4).
            if (absDy >= verticalDeadZonePx) {
                if (absDy > absDx * VERTICAL_AXIS_RATIO) {
                    activateSwipe(keyboardView, event, currentX, currentY, AXIS_VERTICAL, dy);
                    return true;
                }
                if (absDx >= horizontalDeadZonePx) {
                    // Ambiguous steep diagonal: release cleanly without triggering Spacebar picker.
                    if (initialKeyType == KEY_SPACEBAR && DISABLE_SPACEBAR_LONG_PRESS) {
                        dropBufferedDownAndPassthrough();
                        return true;
                    }
                    flushBufferedDownAndPassthrough(keyboardView);
                    return false;
                }
            }

            // While pending on buffered Shift/Spacebar, swallow minor jitter until threshold.
            return bufferedDown != null;
        }

        // Active locked-axis tracking: completely ignore drift on the perpendicular axis.
        if (isSwipeActive()) {
            if (activeAxis == AXIS_HORIZONTAL) {
                float deltaX = currentX - lastStepX;
                if (Math.abs(deltaX) >= horizontalStepPx) {
                    int steps = (int) (deltaX / horizontalStepPx);
                    if (steps != 0) {
                        lastStepX += steps * horizontalStepPx;
                        dispatchHorizontalSteps(keyboardView, steps);
                    }
                }
            } else if (activeAxis == AXIS_VERTICAL) {
                float deltaY = currentY - lastStepY;
                if (Math.abs(deltaY) >= verticalStepPx) {
                    int steps = (int) (deltaY / verticalStepPx);
                    if (steps != 0) {
                        lastStepY += steps * verticalStepPx;
                        dispatchVerticalSteps(keyboardView, steps);
                    }
                }
            }
            return true;
        }

        return false;
    }

    private static boolean handleActionEnd(ViewGroup keyboardView, MotionEvent event, int action) {
        boolean wasActive = isSwipeActive();
        int endedKeyType = initialKeyType;
        long pressDurationMs = event.getEventTime() - downTimeMs;
        MotionEvent pendingDown = bufferedDown;

        cancelPendingShiftHold();
        bufferedDown = null;
        state = STATE_IDLE;
        activeAxis = AXIS_NONE;
        initialKeyType = KEY_IGNORED;
        activePointerId = MotionEvent.INVALID_POINTER_ID;
        useExactSelectionRange = false;
        activeViewRef = new WeakReference<>(null);

        if (wasActive) {
            if (pendingDown != null) {
                pendingDown.recycle();
            }
            return true;
        }

        if (pendingDown != null) {
            try {
                if (action == MotionEvent.ACTION_UP) {
                    // On Spacebar, drop long holds silently (no picker dialog, no stray space).
                    boolean shouldReplay = endedKeyType != KEY_SPACEBAR
                            || pressDurationMs < SPACEBAR_MAX_TAP_MS;
                    if (shouldReplay) {
                        replayToView(keyboardView, pendingDown);
                        replayToView(keyboardView, event);
                    }
                }
            } finally {
                pendingDown.recycle();
            }
            return true;
        }

        return false;
    }

    private static void activateSwipe(
            ViewGroup keyboardView,
            MotionEvent currentEvent,
            float currentX,
            float currentY,
            int axis,
            float initialDelta) {
        cancelPendingShiftHold();

        if (bufferedDown != null) {
            // Shift/Spacebar was never sent to Gboard; simply drop the buffered down event.
            recycleBufferedDown();
        } else {
            // Cancel the pending letter, Delete, or unbuffered Spacebar press in Gboard.
            MotionEvent cancelEvent = MotionEvent.obtain(currentEvent);
            cancelEvent.setAction(MotionEvent.ACTION_CANCEL);
            try {
                replayToView(keyboardView, cancelEvent);
            } finally {
                cancelEvent.recycle();
            }
        }

        activeAxis = axis;
        lastStepX = currentX;
        lastStepY = currentY;
        useExactSelectionRange = false;

        if (initialKeyType == KEY_SHIFT) {
            state = STATE_SELECTING_FROM_SHIFT;
            if (axis == AXIS_HORIZONTAL) {
                initializeHorizontalSelection(keyboardView, true);
            }
        } else if (initialKeyType == KEY_DELETE) {
            state = STATE_SELECTING_FROM_DELETE;
            if (axis == AXIS_HORIZONTAL) {
                initializeHorizontalSelection(keyboardView, false);
            }
        } else {
            state = STATE_MOVING_CURSOR;
        }

        // Emit 1 immediate step in the drag direction so activation feels responsive.
        int initialStep = initialDelta > 0f ? 1 : -1;
        if (axis == AXIS_HORIZONTAL) {
            dispatchHorizontalSteps(keyboardView, initialStep);
        } else {
            dispatchVerticalSteps(keyboardView, initialStep);
        }
    }

    private static boolean isSwipeActive() {
        return state == STATE_MOVING_CURSOR
                || state == STATE_SELECTING_FROM_SHIFT
                || state == STATE_SELECTING_FROM_DELETE;
    }

    /**************************************************************************
     *                    BUFFERED DOWN & HOLD SUPPORT                        *
     **************************************************************************/

    private static void scheduleShiftHoldFlush(ViewGroup keyboardView) {
        cancelPendingShiftHold();
        final WeakReference<ViewGroup> viewRef = new WeakReference<>(keyboardView);
        pendingShiftHoldRunnable = new Runnable() {
            @Override
            public void run() {
                pendingShiftHoldRunnable = null;
                ViewGroup view = viewRef.get();
                if (view != null
                        && state == STATE_PENDING
                        && initialKeyType == KEY_SHIFT
                        && bufferedDown != null) {
                    flushBufferedDownAndPassthrough(view);
                }
            }
        };
        keyboardView.postDelayed(pendingShiftHoldRunnable, SHIFT_HOLD_DELAY_MS);
    }

    private static void cancelPendingShiftHold() {
        ViewGroup view = activeViewRef.get();
        if (view != null && pendingShiftHoldRunnable != null) {
            view.removeCallbacks(pendingShiftHoldRunnable);
        }
        pendingShiftHoldRunnable = null;
    }

    private static void flushBufferedDownAndPassthrough(ViewGroup keyboardView) {
        cancelPendingShiftHold();
        state = STATE_PASSTHROUGH;
        MotionEvent down = bufferedDown;
        bufferedDown = null;
        if (down != null) {
            try {
                replayToView(keyboardView, down);
            } finally {
                down.recycle();
            }
        }
    }

    private static void dropBufferedDownAndPassthrough() {
        cancelPendingShiftHold();
        state = STATE_PASSTHROUGH;
        recycleBufferedDown();
    }

    private static void recycleBufferedDown() {
        if (bufferedDown != null) {
            bufferedDown.recycle();
            bufferedDown = null;
        }
    }

    private static void replayToView(ViewGroup view, MotionEvent event) {
        isReplayingEvent = true;
        try {
            view.dispatchTouchEvent(event);
        } finally {
            isReplayingEvent = false;
        }
    }

    /**************************************************************************
     *                 CURSOR & GRANULAR SELECTION DISPATCH                   *
     **************************************************************************/

    private static void initializeHorizontalSelection(ViewGroup keyboardView, boolean fromShift) {
        useExactSelectionRange = false;
        InputConnection connection = resolveInputConnection(keyboardView);
        if (connection == null) {
            return;
        }

        try {
            ExtractedText extracted = connection.getExtractedText(new ExtractedTextRequest(), 0);
            if (extracted != null
                    && extracted.text != null
                    && extracted.selectionStart >= 0
                    && extracted.selectionEnd >= 0) {
                selectionTextLength = extracted.text.length();
                int selMin = Math.min(extracted.selectionStart, extracted.selectionEnd);
                int selMax = Math.max(extracted.selectionStart, extracted.selectionEnd);
                selMin = Math.max(0, Math.min(selectionTextLength, selMin));
                selMax = Math.max(0, Math.min(selectionTextLength, selMax));

                if (fromShift) {
                    // Shift anchors the LEFT edge and moves the RIGHT handle.
                    selectionAnchor = selMin;
                    selectionFocus = selMax;
                } else {
                    // Delete anchors the RIGHT edge and moves the LEFT handle.
                    selectionAnchor = selMax;
                    selectionFocus = selMin;
                }
                useExactSelectionRange = true;
            }
        } catch (Throwable ignored) {
            useExactSelectionRange = false;
        }
    }

    private static void dispatchHorizontalSteps(ViewGroup keyboardView, int steps) {
        InputConnection connection = resolveInputConnection(keyboardView);
        if (connection == null || steps == 0) {
            return;
        }

        boolean isSelecting =
                state == STATE_SELECTING_FROM_SHIFT || state == STATE_SELECTING_FROM_DELETE;
        int keyCode = steps > 0 ? KeyEvent.KEYCODE_DPAD_RIGHT : KeyEvent.KEYCODE_DPAD_LEFT;

        if (isSelecting) {
            if (useExactSelectionRange) {
                int nextFocus = Math.max(0, Math.min(selectionTextLength, selectionFocus + steps));
                if (nextFocus != selectionFocus) {
                    selectionFocus = nextFocus;
                    int start = Math.min(selectionAnchor, selectionFocus);
                    int end = Math.max(selectionAnchor, selectionFocus);
                    try {
                        connection.setSelection(start, end);
                    } catch (Throwable ignored) {
                        useExactSelectionRange = false;
                        sendDpadKeyEvents(connection, keyCode, Math.abs(steps), true);
                    }
                }
            } else {
                sendDpadKeyEvents(connection, keyCode, Math.abs(steps), true);
            }
            return;
        }

        sendDpadKeyEvents(connection, keyCode, Math.abs(steps), false);
    }

    private static void dispatchVerticalSteps(ViewGroup keyboardView, int steps) {
        InputConnection connection = resolveInputConnection(keyboardView);
        if (connection == null || steps == 0) {
            return;
        }

        boolean isSelecting =
                state == STATE_SELECTING_FROM_SHIFT || state == STATE_SELECTING_FROM_DELETE;
        int keyCode = steps > 0 ? KeyEvent.KEYCODE_DPAD_DOWN : KeyEvent.KEYCODE_DPAD_UP;
        sendDpadKeyEvents(connection, keyCode, Math.abs(steps), isSelecting);
    }

    private static void sendDpadKeyEvents(
            InputConnection connection,
            int keyCode,
            int count,
            boolean withShift) {
        int metaState = withShift ? (KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON) : 0;
        int flags = KeyEvent.FLAG_SOFT_KEYBOARD | KeyEvent.FLAG_KEEP_TOUCH_MODE;

        boolean shiftSent = false;
        try {
            if (withShift) {
                long shiftDownTime = SystemClock.uptimeMillis();
                KeyEvent shiftDown = new KeyEvent(
                        shiftDownTime, shiftDownTime, KeyEvent.ACTION_DOWN,
                        KeyEvent.KEYCODE_SHIFT_LEFT, 0, metaState,
                        KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD);
                connection.sendKeyEvent(shiftDown);
                shiftSent = true;
            }

            for (int i = 0; i < count; i++) {
                long now = SystemClock.uptimeMillis();
                KeyEvent down = new KeyEvent(
                        now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState,
                        KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD);
                KeyEvent up = new KeyEvent(
                        now, now, KeyEvent.ACTION_UP, keyCode, 0, metaState,
                        KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD);
                connection.sendKeyEvent(down);
                connection.sendKeyEvent(up);
            }
        } catch (Throwable ignored) {
            // Ignore IPC errors from disconnected editors.
        } finally {
            if (shiftSent) {
                long shiftUpTime = SystemClock.uptimeMillis();
                KeyEvent shiftUp = new KeyEvent(
                        shiftUpTime, shiftUpTime, KeyEvent.ACTION_UP,
                        KeyEvent.KEYCODE_SHIFT_LEFT, 0, 0,
                        KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD);
                try {
                    connection.sendKeyEvent(shiftUp);
                } catch (Throwable ignored) {
                    // Ignore IPC errors on Shift release.
                }
            }
        }
    }

    /**************************************************************************
     *                       KEY & VIEW CLASSIFICATION                        *
     **************************************************************************/

    private static int classifyTouchedKey(ViewGroup keyboardView, MotionEvent event) {
        float rawX = event.getRawX();
        float rawY = event.getRawY();

        View touchedKey = findTouchedSoftKey(keyboardView, rawX, rawY);
        if (touchedKey == null) {
            // Allow seamless swipe on tiny inter-key gaps in the upper/middle letter rows.
            if (event.getY() < keyboardView.getHeight() * 0.72f
                    && countSoftKeys(keyboardView, 15) >= 15) {
                return KEY_CURSOR;
            }
            return KEY_IGNORED;
        }

        String idName = getResourceEntryNameSafe(touchedKey);
        if (idName != null) {
            String lowerId = idName.toLowerCase(Locale.ROOT);
            if (lowerId.contains("shift")) {
                return KEY_SHIFT;
            }
            if (lowerId.contains("del") && !lowerId.contains("delay")) {
                return KEY_DELETE;
            }
            if (lowerId.contains("space")) {
                return KEY_SPACEBAR;
            }
            if (lowerId.contains("switch_to_symbol")
                    || lowerId.contains("switch_to_alphabet")
                    || lowerId.contains("switch_to_digit")
                    || lowerId.contains("switch_to_next_language")
                    || lowerId.contains("language")
                    || lowerId.contains("globe")
                    || lowerId.contains("ime_action")
                    || lowerId.contains("enter")
                    || lowerId.contains("emoji")
                    || lowerId.contains("voice")
                    || lowerId.contains("mic")) {
                return KEY_IGNORED;
            }
        }

        CharSequence descSeq = touchedKey.getContentDescription();
        if (descSeq != null) {
            String desc = descSeq.toString().toLowerCase(Locale.ROOT).trim();
            if (desc.contains("shift") || desc.contains("mayús") || desc.contains("caps") || desc.contains("bloq")) {
                return KEY_SHIFT;
            }
            if (desc.contains("delete") || desc.contains("backspace") || desc.contains("borrar") || desc.contains("supr")) {
                return KEY_DELETE;
            }
            if (desc.contains("space") || desc.contains("espacio")) {
                return KEY_SPACEBAR;
            }
            if (desc.contains("symbol") || desc.contains("símbolo")
                    || desc.contains("language") || desc.contains("idioma") || desc.contains("globe")
                    || desc.contains("enter") || desc.contains("search") || desc.contains("send")
                    || desc.contains("done") || desc.contains("next") || desc.contains("go")
                    || desc.contains("buscar") || desc.contains("enviar") || desc.contains("listo")
                    || desc.contains("siguiente") || desc.contains("intro")
                    || desc.contains("emoji") || desc.contains("voice") || desc.contains("dictado")
                    || desc.contains("micr")) {
                return KEY_IGNORED;
            }
        }

        String label = findFirstChildLabel(touchedKey);
        if (label != null) {
            String trimmed = label.trim();
            if ("?123".equals(trimmed) || "ABC".equals(trimmed)
                    || "123".equals(trimmed) || "=\\<".equals(trimmed)) {
                return KEY_IGNORED;
            }
            if ("⇧".equals(trimmed)) {
                return KEY_SHIFT;
            }
            if ("⌫".equals(trimmed)) {
                return KEY_DELETE;
            }
        }

        return KEY_CURSOR;
    }

    private static View findTouchedSoftKey(ViewGroup parent, float rawX, float rawY) {
        for (int i = parent.getChildCount() - 1; i >= 0; i--) {
            View child = parent.getChildAt(i);
            if (child == null || child.getVisibility() != View.VISIBLE) {
                continue;
            }

            // Skip scrollable panels (Emoji, Stickers, Clipboard, etc.).
            if (isScrollableContainer(child)) {
                continue;
            }

            child.getLocationOnScreen(TEMP_LOC);
            float left = TEMP_LOC[0];
            float top = TEMP_LOC[1];
            float right = left + child.getWidth();
            float bottom = top + child.getHeight();
            if (rawX < left || rawX > right || rawY < top || rawY > bottom) {
                continue;
            }

            if (isSoftKeyView(child)) {
                return child;
            }
            if (child instanceof ViewGroup) {
                View nested = findTouchedSoftKey((ViewGroup) child, rawX, rawY);
                if (nested != null) {
                    return nested;
                }
            }
        }
        return null;
    }

    private static int countSoftKeys(ViewGroup parent, int stopAt) {
        int count = 0;
        for (int i = 0; i < parent.getChildCount(); i++) {
            View child = parent.getChildAt(i);
            if (child == null || child.getVisibility() != View.VISIBLE) {
                continue;
            }
            if (isSoftKeyView(child)) {
                count++;
                if (count >= stopAt) {
                    return count;
                }
            } else if (child instanceof ViewGroup && !isScrollableContainer(child)) {
                count += countSoftKeys((ViewGroup) child, stopAt - count);
                if (count >= stopAt) {
                    return count;
                }
            }
        }
        return count;
    }

    private static boolean isSoftKeyView(View view) {
        return view.getClass().getName().endsWith(".SoftKeyView");
    }

    private static boolean isScrollableContainer(View view) {
        if (view instanceof ScrollView
                || view instanceof HorizontalScrollView
                || view instanceof AbsListView) {
            return true;
        }
        String name = view.getClass().getName();
        return name.contains("RecyclerView") || name.contains("ViewPager");
    }

    private static String getResourceEntryNameSafe(View view) {
        int id = view.getId();
        if (id == View.NO_ID) {
            return null;
        }
        try {
            return view.getResources().getResourceEntryName(id);
        } catch (Resources.NotFoundException ignored) {
            return null;
        }
    }

    private static String findFirstChildLabel(View view) {
        if (view instanceof TextView) {
            CharSequence text = ((TextView) view).getText();
            if (text != null && text.length() > 0) {
                return text.toString();
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                String label = findFirstChildLabel(group.getChildAt(i));
                if (label != null) {
                    return label;
                }
            }
        }
        return null;
    }

    /**************************************************************************
     *                              UTILITIES                                 *
     **************************************************************************/

    private static InputConnection resolveInputConnection(View view) {
        InputMethodService service = activeServiceRef.get();
        if (service == null && view != null) {
            service = unwrapInputMethodService(view.getContext());
            if (service != null) {
                activeServiceRef = new WeakReference<>(service);
            }
        }
        return service != null ? service.getCurrentInputConnection() : null;
    }

    private static InputMethodService unwrapInputMethodService(Context context) {
        while (context instanceof ContextWrapper) {
            if (context instanceof InputMethodService) {
                return (InputMethodService) context;
            }
            context = ((ContextWrapper) context).getBaseContext();
        }
        return null;
    }

    private static float dpToPx(View view, float dp) {
        return dp * view.getResources().getDisplayMetrics().density;
    }
}
