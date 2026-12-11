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
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.TextView;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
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

    // Movement threshold (dp) on Letters, Delete, and Emoji grid to cancel popups/hold early.
    private static final float EARLY_CANCEL_DP = 8.0f;

    // Maximum selected length eligible for single-line anchor alignment before vertical swipe.
    private static final int SINGLE_LINE_MAX_CHARS = 60;

    // Feature toggles for Spacebar and Enter.
    private static final boolean INCLUDE_SPACEBAR = true;
    private static final boolean DISABLE_SPACEBAR_LONG_PRESS = true;
    private static final boolean DISABLE_ENTER_LONG_PRESS = true;

    // Maximum press duration (ms) for buffered keys and emoji header taps.
    private static final long BUFFERED_MAX_TAP_MS = 300L;

    // Minimum keyboard height (dp) to skip header/suggestion strip views.
    private static final float MIN_KEYBOARD_HEIGHT_DP = 120.0f;

    // Emoji picker geometry guards (vertical grid body, category headers, and empty grid areas).
    private static final float MIN_EMOJI_GRID_HEIGHT_DP = 80.0f;
    private static final float MAX_EMOJI_HEADER_HEIGHT_DP = 56.0f;
    private static final float MIN_EMOJI_HEADER_WIDTH_RATIO = 0.75f;
    private static final float EMPTY_EMOJI_GAP_MARGIN_DP = 4.0f;

    // Material AppBarLayout.LayoutParams scroll flag bitmasks.
    private static final int APPBAR_SCROLL_FLAG_SCROLL = 0x01;
    private static final int APPBAR_SCROLL_FLAG_ENTER_ALWAYS_MASK = 0x0C;
    private static final int APPBAR_SCROLL_FLAG_VALID_MASK = 0x3F;

    // Hold guards before yielding to Gboard long-press popups or native Delete repeat.
    private static final long LETTER_LONG_PRESS_GUARD_MS = 220L;
    private static final long DELETE_LONG_PRESS_GUARD_MS = 320L;

    // Equivalent to android.view.View.NO_ID (-1).
    private static final int NO_VIEW_ID = -1;

    /**************************************************************************
     *                          INTERNAL STATE                                *
     **************************************************************************/

    private static final int STATE_IDLE = 0;
    private static final int STATE_PENDING = 1;
    private static final int STATE_MOVING_CURSOR = 2;
    private static final int STATE_SELECTING = 3;
    private static final int STATE_PASSTHROUGH = 4;

    private static final int AXIS_NONE = 0;
    private static final int AXIS_HORIZONTAL = 1;
    private static final int AXIS_VERTICAL = 2;

    private static final int KEY_IGNORED = 0;
    private static final int KEY_CURSOR = 1;
    private static final int KEY_SHIFT = 2;
    private static final int KEY_DELETE = 3;
    private static final int KEY_SPACEBAR = 4;
    private static final int KEY_ENTER = 5;
    private static final int KEY_EMOJI_AREA = 6;
    private static final int KEY_EMOJI_HEADER = 7;

    private static final int[] TEMP_LOC = new int[2];

    private static WeakReference<InputMethodService> activeServiceRef = new WeakReference<>(null);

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
    private static float earlyCancelPx = 0f;
    private static long downTimeMs = 0L;

    // Re-entrancy guard when replaying synthetic events to SoftKeyboardView.
    private static boolean isReplayingEvent = false;

    // Tracks whether a Letter, Delete, or Emoji press was already cancelled early during a swipe.
    private static boolean keyCancelledEarly = false;

    // Buffered ACTION_DOWN for Shift, Spacebar, and Enter (no hold timeout).
    private static MotionEvent bufferedDown = null;

    // Granular horizontal selection tracking (anchor stays fixed, focus moves per step).
    private static boolean useExactSelectionRange = false;
    private static int selectionAnchor = 0;
    private static int selectionFocus = 0;
    private static int selectionTextLength = 0;

    // Remembers where a SwipeSelection selection started so Spacebar hold acts as Cancel.
    private static int lastSelectionOrigin = -1;

    // Cached Emoji Kitchen AppBarLayout and its resolved setExpanded method.
    private static WeakReference<ViewGroup> activeEmojiAppBarRef = new WeakReference<>(null);
    private static Method cachedAppBarSetExpanded = null;
    private static int cachedAppBarSetExpandedArity = 0;
    private static boolean appBarSetExpandedSearched = false;

    private SwipeSelectionHelper() {
    }

    /**************************************************************************
     *                       LIFECYCLE ENTRY POINTS                           *
     **************************************************************************/

    public static void setActiveService(InputMethodService service) {
        if (service != null) {
            activeServiceRef = new WeakReference<>(service);
        }
        lastSelectionOrigin = -1;
        resetState();
        ViewGroup emojiAppBar = activeEmojiAppBarRef.get();
        if (emojiAppBar != null && emojiAppBar.isAttachedToWindow()) {
            onAppBarAttached(emojiAppBar);
        }
    }

    public static void onAppBarAttached(final ViewGroup appBar) {
        if (appBar == null) {
            return;
        }
        appBar.post(new Runnable() {
            @Override
            public void run() {
                if (!appBar.isAttachedToWindow() || !isEmojiKitchenAppBar(appBar)) {
                    return;
                }
                activeEmojiAppBarRef = new WeakReference<>(appBar);
                stripEnterAlwaysFlags(appBar);
                collapseAppBar(appBar);
            }
        });
    }

    public static void resetState() {
        recycleBufferedDown();
        state = STATE_IDLE;
        activeAxis = AXIS_NONE;
        initialKeyType = KEY_IGNORED;
        activePointerId = MotionEvent.INVALID_POINTER_ID;
        keyCancelledEarly = false;
        useExactSelectionRange = false;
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

        // Multi-touch while pending: flush quick Shift/Spacebar/Enter taps, drop long holds.
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            if (state == STATE_PENDING) {
                boolean isLongHold = (event.getEventTime() - downTimeMs) >= BUFFERED_MAX_TAP_MS;
                if (bufferedDown != null
                        && initialKeyType != KEY_SHIFT
                        && isLongHold) {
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

        if (keyType == KEY_ENTER && !DISABLE_ENTER_LONG_PRESS) {
            state = STATE_PASSTHROUGH;
            return false;
        }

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
        earlyCancelPx = dpToPx(keyboardView, EARLY_CANCEL_DP);
        state = STATE_PENDING;

        // Buffer ACTION_DOWN without hold timeout on Shift, Spacebar, and Enter.
        if (keyType == KEY_SHIFT
                || (keyType == KEY_SPACEBAR && DISABLE_SPACEBAR_LONG_PRESS)
                || (keyType == KEY_ENTER && DISABLE_ENTER_LONG_PRESS)) {
            bufferedDown = MotionEvent.obtain(event);
            return true;
        }

        // Letters, Delete, Emoji panel, and unbuffered Spacebar pass ACTION_DOWN immediately.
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
            // Enter only suppresses long-press; never activates cursor swipe.
            if (initialKeyType == KEY_ENTER) {
                return true;
            }

            // If Spacebar swipe is disabled (only blocking long-press), keep swallowing moves.
            if (initialKeyType == KEY_SPACEBAR && !INCLUDE_SPACEBAR) {
                return bufferedDown != null;
            }

            float dx = currentX - downX;
            float dy = currentY - downY;
            float absDx = Math.abs(dx);
            float absDy = Math.abs(dy);
            long elapsedMs = event.getEventTime() - downTimeMs;

            // Emoji panel: horizontal cursor swipe only; yield vertical movement to RecyclerView.
            if (isEmojiKey(initialKeyType)) {
                if (!keyCancelledEarly && absDy >= earlyCancelPx && absDy > absDx) {
                    state = STATE_PASSTHROUGH;
                    return false;
                }
                if (!keyCancelledEarly && absDx >= earlyCancelPx && absDx > absDy) {
                    sendCancelToView(keyboardView, event);
                    keyCancelledEarly = true;
                }
                if (!keyCancelledEarly
                        && initialKeyType == KEY_EMOJI_AREA
                        && elapsedMs > LETTER_LONG_PRESS_GUARD_MS) {
                    state = STATE_PASSTHROUGH;
                    return false;
                }
                if (absDx >= horizontalDeadZonePx && absDx >= absDy) {
                    activateSwipe(keyboardView, event, currentX, currentY, AXIS_HORIZONTAL, dx);
                    return true;
                }
                return keyCancelledEarly;
            }

            // Movement-aware guard for unbuffered keys (Letters and Delete).
            if (bufferedDown == null) {
                // Cancel Gboard's preview/popup/delete timer early once deliberate movement starts.
                if (!keyCancelledEarly
                        && (absDx >= earlyCancelPx || absDy >= earlyCancelPx)) {
                    sendCancelToView(keyboardView, event);
                    keyCancelledEarly = true;
                }
                // Only yield to A-Z long-press popups or native Delete repeat if finger stayed still.
                long guardMs = initialKeyType == KEY_DELETE
                        ? DELETE_LONG_PRESS_GUARD_MS
                        : LETTER_LONG_PRESS_GUARD_MS;
                if (!keyCancelledEarly && elapsedMs > guardMs) {
                    state = STATE_PASSTHROUGH;
                    return false;
                }
            }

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
                    // Ambiguous steep diagonal: drop buffered Shift/Spacebar so nothing fires.
                    if (bufferedDown != null) {
                        dropBufferedDownAndPassthrough();
                        return true;
                    }
                    state = STATE_PASSTHROUGH;
                    return keyCancelledEarly;
                }
            }

            // Swallow pending moves for buffered keys or already-cancelled slow swipes.
            return bufferedDown != null || keyCancelledEarly;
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
        boolean wasKeyCancelled = keyCancelledEarly;
        int endedKeyType = initialKeyType;
        long pressDurationMs = event.getEventTime() - downTimeMs;

        int pointerIndex = event.findPointerIndex(activePointerId);
        if (pointerIndex < 0) {
            pointerIndex = 0;
        }
        float absDx = Math.abs(event.getX(pointerIndex) - downX);
        float absDy = Math.abs(event.getY(pointerIndex) - downY);
        MotionEvent pendingDown = bufferedDown;

        bufferedDown = null;
        state = STATE_IDLE;
        activeAxis = AXIS_NONE;
        initialKeyType = KEY_IGNORED;
        activePointerId = MotionEvent.INVALID_POINTER_ID;
        keyCancelledEarly = false;
        useExactSelectionRange = false;

        if (wasActive || wasKeyCancelled) {
            if (pendingDown != null) {
                pendingDown.recycle();
            }
            return true;
        }

        if (pendingDown != null) {
            try {
                if (action == MotionEvent.ACTION_UP) {
                    boolean isQuickTap = pressDurationMs < BUFFERED_MAX_TAP_MS;
                    boolean stayedInsideEnter = endedKeyType != KEY_ENTER
                            || (absDx < horizontalDeadZonePx && absDy < verticalDeadZonePx);
                    if (isQuickTap && stayedInsideEnter) {
                        if (endedKeyType != KEY_SHIFT) {
                            lastSelectionOrigin = -1;
                        }
                        replayToView(keyboardView, pendingDown);
                        replayToView(keyboardView, event);
                    } else if (endedKeyType == KEY_SPACEBAR && !isQuickTap) {
                        // Long-held Spacebar released without swiping: cancel selection to origin.
                        clearSelectionIfActive(keyboardView);
                    }
                }
            } finally {
                pendingDown.recycle();
            }
            return true;
        }

        // Clean tap on an emoji category subtitle row inserts a space.
        if (endedKeyType == KEY_EMOJI_HEADER
                && action == MotionEvent.ACTION_UP
                && pressDurationMs < BUFFERED_MAX_TAP_MS
                && absDx < earlyCancelPx
                && absDy < earlyCancelPx) {
            insertSpace(keyboardView);
            return false;
        }

        // Normal unbuffered tap (Letter, Delete, or Emoji) invalidates any tracked selection origin.
        if (endedKeyType == KEY_CURSOR
                || endedKeyType == KEY_DELETE
                || endedKeyType == KEY_EMOJI_AREA) {
            lastSelectionOrigin = -1;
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
        if (bufferedDown != null) {
            // Shift/Spacebar was never sent to Gboard; simply drop the buffered down event.
            recycleBufferedDown();
        } else if (!keyCancelledEarly) {
            // Cancel the pending letter, Delete, Emoji, or unbuffered Spacebar press in Gboard.
            sendCancelToView(keyboardView, currentEvent);
        }

        activeAxis = axis;
        lastStepX = currentX;
        lastStepY = currentY;
        useExactSelectionRange = false;

        boolean collapsedSelection = false;
        if (initialKeyType == KEY_SHIFT || initialKeyType == KEY_DELETE) {
            state = STATE_SELECTING;
            if (axis == AXIS_HORIZONTAL) {
                // Original SwipeSelection rule: initial swipe direction chooses the moving handle.
                initializeHorizontalSelection(keyboardView, initialDelta > 0f);
            } else {
                // Track origin and align single-line edge only when anchor opposes swipe direction.
                prepareVerticalSelection(
                        resolveInputConnection(keyboardView),
                        initialDelta > 0f);
            }
        } else {
            state = STATE_MOVING_CURSOR;
            lastSelectionOrigin = -1;
            // Explicitly collapse any active selection to the directional edge (SwipeSelection Pro).
            collapsedSelection = collapseSelectionForCursorMove(keyboardView, initialDelta > 0f);
        }

        // Emit 1 immediate step unless we just collapsed an active selection onto its edge.
        if (!collapsedSelection) {
            int initialStep = initialDelta > 0f ? 1 : -1;
            if (axis == AXIS_HORIZONTAL) {
                dispatchHorizontalSteps(keyboardView, initialStep);
            } else {
                dispatchVerticalSteps(keyboardView, initialStep);
            }
        }
    }

    private static boolean isSwipeActive() {
        return state == STATE_MOVING_CURSOR || state == STATE_SELECTING;
    }

    private static boolean isEmojiKey(int keyType) {
        return keyType == KEY_EMOJI_AREA || keyType == KEY_EMOJI_HEADER;
    }

    /**************************************************************************
     *                    EVENT BUFFERING & REPLAY HELPERS                    *
     **************************************************************************/

    private static void sendCancelToView(ViewGroup keyboardView, MotionEvent sourceEvent) {
        MotionEvent cancelEvent = MotionEvent.obtain(sourceEvent);
        cancelEvent.setAction(MotionEvent.ACTION_CANCEL);
        try {
            replayToView(keyboardView, cancelEvent);
        } finally {
            cancelEvent.recycle();
        }
    }

    private static void flushBufferedDownAndPassthrough(ViewGroup keyboardView) {
        state = STATE_PASSTHROUGH;
        keyCancelledEarly = false;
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
        state = STATE_PASSTHROUGH;
        keyCancelledEarly = false;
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

    private static void insertSpace(ViewGroup keyboardView) {
        InputConnection connection = resolveInputConnection(keyboardView);
        if (connection == null) {
            return;
        }
        try {
            connection.commitText(" ", 1);
            lastSelectionOrigin = -1;
        } catch (Throwable ignored) {
            // Ignore IPC errors from disconnected editors.
        }
    }

    private static boolean collapseSelectionForCursorMove(
            ViewGroup keyboardView,
            boolean moveToEnd) {
        InputConnection connection = resolveInputConnection(keyboardView);
        if (connection == null) {
            return false;
        }

        try {
            ExtractedText extracted = connection.getExtractedText(new ExtractedTextRequest(), 0);
            if (extracted != null && extracted.selectionStart >= 0 && extracted.selectionEnd >= 0) {
                if (extracted.selectionStart == extracted.selectionEnd) {
                    return false;
                }
                int targetEdge = moveToEnd
                        ? Math.max(extracted.selectionStart, extracted.selectionEnd)
                        : Math.min(extracted.selectionStart, extracted.selectionEnd);
                if (extracted.text != null) {
                    targetEdge = Math.max(0, Math.min(extracted.text.length(), targetEdge));
                }
                connection.setSelection(targetEdge, targetEdge);
                return true;
            }
        } catch (Throwable ignored) {
            // Fall through to standard DPAD step.
        }
        return false;
    }

    private static void initializeHorizontalSelection(ViewGroup keyboardView, boolean movingRight) {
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

                if (selMin == selMax) {
                    lastSelectionOrigin = selMin;
                } else if (lastSelectionOrigin < selMin || lastSelectionOrigin > selMax) {
                    lastSelectionOrigin = -1;
                }

                if (movingRight) {
                    // Initial swipe RIGHT anchors the LEFT edge and moves the RIGHT handle.
                    selectionAnchor = selMin;
                    selectionFocus = selMax;
                } else {
                    // Initial swipe LEFT anchors the RIGHT edge and moves the LEFT handle.
                    selectionAnchor = selMax;
                    selectionFocus = selMin;
                }
                useExactSelectionRange = true;
            }
        } catch (Throwable ignored) {
            useExactSelectionRange = false;
        }
    }

    private static void prepareVerticalSelection(
            InputConnection connection,
            boolean movingDown) {
        if (connection == null) {
            return;
        }

        try {
            ExtractedText extracted = connection.getExtractedText(new ExtractedTextRequest(), 0);
            if (extracted == null
                    || extracted.text == null
                    || extracted.selectionStart < 0
                    || extracted.selectionEnd < 0) {
                return;
            }

            int len = extracted.text.length();
            int selMin = Math.max(0, Math.min(len, Math.min(extracted.selectionStart, extracted.selectionEnd)));
            int selMax = Math.max(0, Math.min(len, Math.max(extracted.selectionStart, extracted.selectionEnd)));

            if (selMin == selMax) {
                lastSelectionOrigin = selMin;
                return;
            }
            if (lastSelectionOrigin < selMin || lastSelectionOrigin > selMax) {
                lastSelectionOrigin = -1;
            }

            // Skip immediately whenever the anchor is already on the correct side.
            if (!movingDown && extracted.selectionStart > extracted.selectionEnd) {
                return;
            }
            if (movingDown && extracted.selectionStart < extracted.selectionEnd) {
                return;
            }

            int selLen = selMax - selMin;
            if (selLen <= 0 || selLen > SINGLE_LINE_MAX_CHARS) {
                return;
            }

            CharSequence selected = extracted.text.subSequence(selMin, selMax);
            for (int i = 0; i < selected.length(); i++) {
                if (selected.charAt(i) == '\n') {
                    return;
                }
            }

            // Collapse to the anchor edge so vertical Shift + DPAD keeps the original phrase.
            int targetEdge = movingDown ? selMin : selMax;
            connection.setSelection(targetEdge, targetEdge);
        } catch (Throwable ignored) {
            // Fall through to standard vertical selection.
        }
    }

    private static void clearSelectionIfActive(ViewGroup keyboardView) {
        InputConnection connection = resolveInputConnection(keyboardView);
        if (connection == null) {
            lastSelectionOrigin = -1;
            return;
        }

        try {
            ExtractedText extracted = connection.getExtractedText(new ExtractedTextRequest(), 0);
            if (extracted != null && extracted.selectionStart >= 0 && extracted.selectionEnd >= 0) {
                if (extracted.selectionStart != extracted.selectionEnd) {
                    int selMin = Math.min(extracted.selectionStart, extracted.selectionEnd);
                    int selMax = Math.max(extracted.selectionStart, extracted.selectionEnd);
                    int targetPos = (lastSelectionOrigin >= selMin && lastSelectionOrigin <= selMax)
                            ? lastSelectionOrigin
                            : extracted.selectionStart;
                    if (extracted.text != null) {
                        targetPos = Math.max(0, Math.min(extracted.text.length(), targetPos));
                    }
                    connection.setSelection(targetPos, targetPos);
                }
                lastSelectionOrigin = -1;
                return;
            }
        } catch (Throwable ignored) {
            // Fall through to WebView fallback below.
        }

        // Fallback for editors (e.g. WebViews) that do not expose ExtractedText.
        try {
            CharSequence selected = connection.getSelectedText(0);
            if (selected != null && selected.length() > 0) {
                sendDpadKeyEvents(connection, KeyEvent.KEYCODE_DPAD_LEFT, 1, false);
            }
        } catch (Throwable ignored) {
            // Ignore IPC errors.
        } finally {
            lastSelectionOrigin = -1;
        }
    }

    private static void dispatchHorizontalSteps(ViewGroup keyboardView, int steps) {
        InputConnection connection = resolveInputConnection(keyboardView);
        if (connection == null || steps == 0) {
            return;
        }

        boolean isSelecting = state == STATE_SELECTING;
        int keyCode = steps > 0 ? KeyEvent.KEYCODE_DPAD_RIGHT : KeyEvent.KEYCODE_DPAD_LEFT;

        if (isSelecting) {
            if (useExactSelectionRange) {
                int nextFocus = Math.max(0, Math.min(selectionTextLength, selectionFocus + steps));
                if (nextFocus != selectionFocus) {
                    selectionFocus = nextFocus;
                    int start = Math.min(selectionAnchor, selectionFocus);
                    int end = Math.max(selectionAnchor, selectionFocus);
                    try {
                        // Always pass ordered [min, max] for universal editor compatibility.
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

        boolean isSelecting = state == STATE_SELECTING;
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
            int emojiKeyType = classifyEmojiPanelTouch(keyboardView, rawX, rawY);
            if (emojiKeyType != KEY_IGNORED) {
                return emojiKeyType;
            }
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
            if (lowerId.contains("ime_action") || lowerId.contains("enter")) {
                return KEY_ENTER;
            }
            if (lowerId.contains("switch_to_symbol")
                    || lowerId.contains("switch_to_alphabet")
                    || lowerId.contains("switch_to_digit")
                    || lowerId.contains("switch_to_next_language")
                    || lowerId.contains("language")
                    || lowerId.contains("globe")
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
            if (desc.contains("enter") || desc.contains("search") || desc.contains("send")
                    || desc.contains("done") || desc.contains("next") || "go".equals(desc)
                    || desc.contains("buscar") || desc.contains("enviar") || desc.contains("listo")
                    || desc.contains("siguiente") || desc.contains("intro")) {
                return KEY_ENTER;
            }
            if (desc.contains("symbol") || desc.contains("símbolo")
                    || desc.contains("language") || desc.contains("idioma") || desc.contains("globe")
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

    private static int classifyEmojiPanelTouch(ViewGroup keyboardView, float rawX, float rawY) {
        float minGridHeightPx = dpToPx(keyboardView, MIN_EMOJI_GRID_HEIGHT_DP);
        ViewGroup scrollContainer = findTouchedVerticalScrollContainer(
                keyboardView, rawX, rawY, minGridHeightPx);
        if (scrollContainer == null || !isEmojiPickerContainer(scrollContainer, keyboardView)) {
            return KEY_IGNORED;
        }


        float gapMarginPx = dpToPx(keyboardView, EMPTY_EMOJI_GAP_MARGIN_DP);
        View touchedItem = findDirectChildAt(scrollContainer, rawX, rawY);
        if (touchedItem == null) {
            return isNearAnyDirectChild(scrollContainer, rawX, rawY, gapMarginPx)
                    ? KEY_EMOJI_AREA
                    : KEY_EMOJI_HEADER;
        }

        float maxHeaderHeightPx = dpToPx(keyboardView, MAX_EMOJI_HEADER_HEIGHT_DP);
        if (isEmojiCategoryHeader(scrollContainer, touchedItem, maxHeaderHeightPx)
                || isEmptyEmojiSpot(touchedItem, rawX, rawY, gapMarginPx)) {
            return KEY_EMOJI_HEADER;
        }
        return KEY_EMOJI_AREA;
    }

    private static boolean isEmptyEmojiSpot(
            View item,
            float rawX,
            float rawY,
            float gapMarginPx) {
        if (item instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) item;
            View nested = findDirectChildAt(group, rawX, rawY);
            if (nested == null) {
                return !isNearAnyDirectChild(group, rawX, rawY, gapMarginPx)
                        && isNonInteractiveEmptyView(group);
            }
            return isEmptyEmojiSpot(nested, rawX, rawY, gapMarginPx);
        }
        return isNonInteractiveEmptyView(item);
    }

    private static boolean isNonInteractiveEmptyView(View view) {
        if (view.isClickable() || view.isLongClickable()) {
            return false;
        }
        CharSequence desc = view.getContentDescription();
        if (desc != null && desc.length() > 0) {
            return false;
        }
        if (view instanceof TextView) {
            CharSequence text = ((TextView) view).getText();
            if (text != null && text.length() > 0) {
                return false;
            }
        }
        if (view instanceof ImageView && ((ImageView) view).getDrawable() != null) {
            return false;
        }
        return true;
    }

    private static boolean isNearAnyDirectChild(
            ViewGroup parent,
            float rawX,
            float rawY,
            float marginPx) {
        for (int i = parent.getChildCount() - 1; i >= 0; i--) {
            View child = parent.getChildAt(i);
            if (child == null || child.getVisibility() != View.VISIBLE) {
                continue;
            }
            child.getLocationOnScreen(TEMP_LOC);
            float left = TEMP_LOC[0] - marginPx;
            float top = TEMP_LOC[1] - marginPx;
            float right = TEMP_LOC[0] + child.getWidth() + marginPx;
            float bottom = TEMP_LOC[1] + child.getHeight() + marginPx;
            if (rawX >= left && rawX <= right && rawY >= top && rawY <= bottom) {
                return true;
            }
        }
        return false;
    }

    private static boolean isEmojiKitchenAppBar(ViewGroup appBar) {
        if (!(appBar.getParent() instanceof ViewGroup)) {
            return false;
        }
        ViewGroup parent = (ViewGroup) appBar.getParent();
        for (int i = 0; i < parent.getChildCount(); i++) {
            View sibling = parent.getChildAt(i);
            if (sibling != null && sibling != appBar) {
                String cls = sibling.getClass().getName();
                if (cls.contains("EmojiPicker") || containsEmojiToken(sibling)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void stripEnterAlwaysFlags(ViewGroup appBar) {
        for (int i = 0; i < appBar.getChildCount(); i++) {
            View child = appBar.getChildAt(i);
            if (child == null) {
                continue;
            }
            ViewGroup.LayoutParams lp = child.getLayoutParams();
            if (lp == null) {
                continue;
            }
            boolean updated = false;
            try {
                for (Field field : lp.getClass().getDeclaredFields()) {
                    if (field.getType() != int.class || Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    field.setAccessible(true);
                    int flags = field.getInt(lp);
                    if ((flags & APPBAR_SCROLL_FLAG_SCROLL) != 0
                            && (flags & APPBAR_SCROLL_FLAG_ENTER_ALWAYS_MASK) != 0
                            && (flags & ~APPBAR_SCROLL_FLAG_VALID_MASK) == 0) {
                        field.setInt(lp, flags & ~APPBAR_SCROLL_FLAG_ENTER_ALWAYS_MASK);
                        updated = true;
                    }
                }
            } catch (Throwable ignored) {
                // Ignore inaccessible or non-matching LayoutParams.
            }
            if (updated) {
                child.setLayoutParams(lp);
            }
        }
    }

    private static void collapseAppBar(ViewGroup appBar) {
        Method method = resolveAppBarSetExpanded(appBar.getClass());
        if (method == null) {
            return;
        }
        try {
            if (cachedAppBarSetExpandedArity == 3) {
                method.invoke(appBar, Boolean.FALSE, Boolean.FALSE, Boolean.TRUE);
            } else {
                method.invoke(appBar, Boolean.FALSE, Boolean.FALSE);
            }
        } catch (Throwable ignored) {
            // Ignore invocation failures on unexpected Material versions.
        }
    }

    private static Method resolveAppBarSetExpanded(Class<?> appBarClass) {
        if (appBarSetExpandedSearched) {
            return cachedAppBarSetExpanded;
        }
        appBarSetExpandedSearched = true;

        Class<?> cls = appBarClass;
        while (cls != null && cls != ViewGroup.class && cls != View.class) {
            if (cls.getName().endsWith(".AppBarLayout")) {
                Method twoArg = null;
                Method threeArg = null;
                for (Method m : cls.getDeclaredMethods()) {
                    if (m.getReturnType() != void.class || Modifier.isStatic(m.getModifiers())) {
                        continue;
                    }
                    Class<?>[] params = m.getParameterTypes();
                    if (params.length == 3
                            && params[0] == boolean.class
                            && params[1] == boolean.class
                            && params[2] == boolean.class) {
                        threeArg = m;
                    } else if (params.length == 2
                            && params[0] == boolean.class
                            && params[1] == boolean.class) {
                        if ("setExpanded".equals(m.getName()) || twoArg == null) {
                            twoArg = m;
                        }
                    }
                }
                if (threeArg != null) {
                    threeArg.setAccessible(true);
                    cachedAppBarSetExpanded = threeArg;
                    cachedAppBarSetExpandedArity = 3;
                    return threeArg;
                }
                if (twoArg != null) {
                    twoArg.setAccessible(true);
                    cachedAppBarSetExpanded = twoArg;
                    cachedAppBarSetExpandedArity = 2;
                    return twoArg;
                }
                break;
            }
            cls = cls.getSuperclass();
        }
        return null;
    }

    private static ViewGroup findTouchedVerticalScrollContainer(
            ViewGroup parent,
            float rawX,
            float rawY,
            float minHeightPx) {
        for (int i = parent.getChildCount() - 1; i >= 0; i--) {
            View child = parent.getChildAt(i);
            if (child == null || child.getVisibility() != View.VISIBLE) {
                continue;
            }
            if (!isPointInsideView(child, rawX, rawY)) {
                continue;
            }
            if (child instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) child;
                ViewGroup deeper = findTouchedVerticalScrollContainer(
                        group, rawX, rawY, minHeightPx);
                if (deeper != null) {
                    return deeper;
                }
                if (isVerticalScrollContainer(group) && group.getHeight() >= minHeightPx) {
                    return group;
                }
            }
        }
        return null;
    }

    private static boolean isVerticalScrollContainer(View view) {
        if (view instanceof HorizontalScrollView) {
            return false;
        }
        if (view instanceof ScrollView || view instanceof AbsListView) {
            return true;
        }
        return hasSuperclassNamed(view, "RecyclerView");
    }

    private static boolean hasSuperclassNamed(View view, String token) {
        Class<?> cls = view.getClass();
        while (cls != null && cls != ViewGroup.class && cls != View.class) {
            if (cls.getName().contains(token)) {
                return true;
            }
            cls = cls.getSuperclass();
        }
        return false;
    }

    private static boolean isEmojiPickerContainer(ViewGroup container, ViewGroup rootStop) {
        boolean directEmojiContainer = containsEmojiToken(container);
        boolean matchedEmoji = directEmojiContainer;
        View current = container;
        while (current != null) {
            if (isExcludedScrollPanel(current, directEmojiContainer && current != container)) {
                return false;
            }
            if (containsEmojiToken(current)) {
                matchedEmoji = true;
            }
            if (current == rootStop) {
                break;
            }
            if (current.getParent() instanceof View) {
                current = (View) current.getParent();
            } else {
                break;
            }
        }
        if (matchedEmoji) {
            return true;
        }
        return hasEmojiContentSample(container);
    }

    private static boolean isExcludedScrollPanel(View view, boolean ignoreGenericSymbolAncestor) {
        String className = view.getClass().getName().toLowerCase(Locale.ROOT);
        if (className.contains("clipboard")
                || className.contains("sticker")
                || className.contains("gif")
                || className.contains("emoticon")
                || (!ignoreGenericSymbolAncestor && className.contains("symbol"))
                || className.contains("bitmoji")
                || className.contains("translate")) {
            return true;
        }
        String idName = getResourceEntryNameSafe(view);
        if (idName != null) {
            String lowerId = idName.toLowerCase(Locale.ROOT);
            return lowerId.contains("clipboard")
                    || lowerId.contains("sticker")
                    || lowerId.contains("gif")
                    || lowerId.contains("emoticon")
                    || (!ignoreGenericSymbolAncestor && lowerId.contains("symbol"))
                    || lowerId.contains("bitmoji")
                    || lowerId.contains("translate");
        }
        return false;
    }

    private static boolean containsEmojiToken(View view) {
        if (view.getClass().getName().toLowerCase(Locale.ROOT).contains("emoji")) {
            return true;
        }
        String idName = getResourceEntryNameSafe(view);
        return idName != null && idName.toLowerCase(Locale.ROOT).contains("emoji");
    }

    private static boolean hasEmojiContentSample(ViewGroup container) {
        int limit = Math.min(container.getChildCount(), 12);
        for (int i = 0; i < limit; i++) {
            View child = container.getChildAt(i);
            if (child == null || child.getVisibility() != View.VISIBLE) {
                continue;
            }
            if (containsEmojiToken(child)) {
                return true;
            }
            CharSequence desc = child.getContentDescription();
            if (containsEmojiCodePoint(desc)) {
                return true;
            }
            String label = findFirstChildLabel(child);
            if (containsEmojiCodePoint(label)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isEmojiCategoryHeader(
            ViewGroup container,
            View item,
            float maxHeaderHeightPx) {
        if (item instanceof EditText) {
            return false;
        }
        int containerWidth = container.getWidth();
        if (containerWidth <= 0
                || item.getWidth() < containerWidth * MIN_EMOJI_HEADER_WIDTH_RATIO) {
            return false;
        }
        int itemHeight = item.getHeight();
        if (itemHeight <= 0 || itemHeight > maxHeaderHeightPx) {
            return false;
        }
        // Reject full-width rows that hold multiple emoji cells.
        if (item instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) item;
            int visibleChildren = 0;
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = group.getChildAt(i);
                if (child != null && child.getVisibility() == View.VISIBLE) {
                    if (child instanceof EditText) {
                        return false;
                    }
                    visibleChildren++;
                    if (visibleChildren >= 3) {
                        return false;
                    }
                }
            }
        }

        String label = findFirstChildLabel(item);
        if (label == null) {
            return false;
        }
        String trimmed = label.trim();
        if (trimmed.length() < 2 || containsEmojiCodePoint(trimmed)) {
            return false;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isLetter(trimmed.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsEmojiCodePoint(CharSequence text) {
        if (text == null || text.length() == 0) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.isHighSurrogate(ch) || (ch >= 0x2600 && ch <= 0x27BF)) {
                return true;
            }
        }
        return false;
    }

    private static View findDirectChildAt(ViewGroup parent, float rawX, float rawY) {
        for (int i = parent.getChildCount() - 1; i >= 0; i--) {
            View child = parent.getChildAt(i);
            if (child != null
                    && child.getVisibility() == View.VISIBLE
                    && isPointInsideView(child, rawX, rawY)) {
                return child;
            }
        }
        return null;
    }

    private static boolean isPointInsideView(View view, float rawX, float rawY) {
        view.getLocationOnScreen(TEMP_LOC);
        float left = TEMP_LOC[0];
        float top = TEMP_LOC[1];
        float right = left + view.getWidth();
        float bottom = top + view.getHeight();
        return rawX >= left && rawX <= right && rawY >= top && rawY <= bottom;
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

            if (!isPointInsideView(child, rawX, rawY)) {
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
        return hasSuperclassNamed(view, "RecyclerView")
                || hasSuperclassNamed(view, "ViewPager");
    }

    private static String getResourceEntryNameSafe(View view) {
        int id = view.getId();
        if (id == NO_VIEW_ID) {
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
