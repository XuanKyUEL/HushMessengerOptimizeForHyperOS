package app.hushmessenger.extension;

import android.content.ContentResolver;
import android.graphics.Insets;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;

import java.lang.ref.WeakReference;

/**
 * The back swipe in an open chat head. A chat head is a window over other apps, and Messenger goes back in it when
 * the window gets KEYCODE_BACK. With gesture navigation the system turns a swipe in from the edge into that key, but
 * HyperOS keeps the swipe for its launcher while the home screen, or a folder on it, is the app underneath. The chat
 * then gets the bare touches: nothing goes back, and the swipe drags a message into a reply.
 *
 * So this watches the touches of Messenger's chat head window. A swipe the system turns into a back is cancelled for
 * the window, or never reaches it, so one the window sees to its end gets no back from anywhere and is answered here:
 * with the keyboard up it closes the keyboard, otherwise the window gets KEYCODE_BACK. A swipe the system took over is
 * left to the system, since only it knows whether the finger let go or slid back.
 *
 * Like the system, it takes the swipe from the chat a little way in, before Messenger's own swipes start, and shows a
 * back badge ([ChatHeadBackIndicator]) with a tick of the phone where letting go will go back. Taps and up and down
 * drags at the edge stay Messenger's, and so does anything Messenger keeps out of the system's back swipe, like the
 * chat head pictures. Without gesture navigation nothing changes.
 *
 * Public, since the calls come from Messenger's own package. Everything runs on the main thread.
 */
public final class ChatHeadBack {
    static final String KEY = "chat_head_back";

    /** How far in a swipe has to end to go back. */
    static final float BACK_SWIPE_DP = 32f;
    /** The part of a touch slop a swipe goes in before it's taken from Messenger, as the system does. */
    static final float TAKE_SLOP_FRACTION = 0.75f;
    /** The edge used when gesture navigation is on but the window is told of no gesture area, as on HyperOS. */
    static final float FALLBACK_EDGE_DP = 24f;
    /** How long a back the system still sends after ours is dropped, so one swipe never goes back twice. */
    static final long LATE_BACK_DROP_MS = 1500;

    /** The left, right and bottom gesture areas in pixels, or null without gesture navigation. */
    interface GestureArea {
        int[] of(View window);
    }

    static final GestureArea SYSTEM_GESTURE_AREA = ChatHeadBack::systemGestureArea;
    static GestureArea gestureArea = SYSTEM_GESTURE_AREA;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** The window of the swipe being watched, empty when there is none. */
    private static WeakReference<View> swiping = new WeakReference<>(null);
    private static boolean fromLeft;
    private static float downX;
    private static float downY;
    private static float inward;
    private static float sideways;
    private static long startedAt;
    private static boolean keyboardAtStart;
    /** Letting go now goes back. */
    private static boolean armed;
    /** This gesture was taken from Messenger, so the rest of it is kept too. */
    private static boolean holding;
    /** Messenger is being told that a gesture taken from it is over. */
    private static boolean cancelling;
    /** The badge of the swipe being watched. It holds the window, so [forget] lets go of it when the swipe ends. */
    static ChatHeadBackIndicator indicator;

    /** Our own back is on its way through the window. */
    private static boolean sending;
    private static long systemBackAt = -1;
    private static long dropBackUntil = -1;
    private static Runnable pending;

    private ChatHeadBack() {}

    /** Every touch the chat head window gets, before Messenger. True keeps it from Messenger. */
    public static boolean touch(View window, MotionEvent event) {
        if (cancelling) return false;
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) holding = false;
        try {
            follow(window, event, action);
        } catch (Throwable error) {
            forget();
            Settings.hookFailedPrivately(KEY, "Couldn't follow a back swipe in a chat head", error);
        }
        // Messenger was told a gesture taken from it is over, so it gets none of the rest even after a failure.
        boolean keep = holding;
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) holding = false;
        return keep;
    }

    /** Every key the chat head window gets, before Messenger. True drops it: the system's back for a swipe answered here. */
    public static boolean key(View window, KeyEvent event) {
        if (sending || event.getKeyCode() != KeyEvent.KEYCODE_BACK) return false;
        long now = SystemClock.uptimeMillis();
        if (now <= dropBackUntil) {
            if (event.getAction() == KeyEvent.ACTION_UP) dropBackUntil = -1;
            return true;
        }
        systemBackAt = now;
        return false;
    }

    private static void follow(View window, MotionEvent event, int action) {
        if (action == MotionEvent.ACTION_DOWN) {
            start(window, event);
            return;
        }
        if (swiping.get() != window) return;
        switch (action) {
            case MotionEvent.ACTION_MOVE:
                track(window, event);
                takeFromMessenger(window, event);
                break;
            case MotionEvent.ACTION_UP:
                track(window, event);
                finish(window);
                break;
            case MotionEvent.ACTION_POINTER_DOWN: // Two fingers are a pinch, not a back swipe.
            case MotionEvent.ACTION_CANCEL: // The system took it, and shows its own badge.
                forget();
                break;
            default:
                break;
        }
    }

    private static void start(View window, MotionEvent event) {
        forget();
        if (!Settings.running() || !isOpen(window)) return;
        int[] area = gestureArea.of(window);
        if (area == null) return;
        float x = event.getX();
        float y = event.getY();
        boolean left = area[0] > 0 && x <= area[0];
        boolean right = area[1] > 0 && x >= window.getWidth() - area[1];
        if (!left && !right || y >= window.getHeight() - area[2] || keptFromBack(window, Math.round(x), Math.round(y))) return;
        swiping = new WeakReference<>(window);
        fromLeft = left;
        downX = x;
        downY = y;
        inward = 0;
        sideways = 0;
        startedAt = SystemClock.uptimeMillis();
        keyboardAtStart = keyboardShown(window);
    }

    private static void track(View window, MotionEvent event) {
        inward = fromLeft ? event.getX() - downX : downX - event.getX();
        sideways = Math.abs(event.getY() - downY);
        float needed = BACK_SWIPE_DP * window.getResources().getDisplayMetrics().density;
        boolean goesBack = inward >= needed && inward > sideways;
        // Not before a touch slop: where the system answers the swipe, it takes it about there.
        int slop = ViewConfiguration.get(window.getContext()).getScaledTouchSlop();
        float shown = inward > slop && inward > sideways ? inward / needed : 0f;
        if (indicator == null && shown > 0f) indicator = new ChatHeadBackIndicator(window, fromLeft);
        if (indicator != null) indicator.update(event.getY(), shown, goesBack);
        if (goesBack != armed) {
            armed = goesBack;
            tick(window, goesBack);
        }
    }

    /** A little way in, Messenger is told its gesture is over and the rest is kept, so no message moves along. */
    private static void takeFromMessenger(View window, MotionEvent event) {
        if (holding || inward <= sideways) return;
        if (inward < TAKE_SLOP_FRACTION * ViewConfiguration.get(window.getContext()).getScaledTouchSlop()) return;
        holding = true;
        MotionEvent cancel = MotionEvent.obtain(event);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        cancelling = true;
        try {
            window.dispatchTouchEvent(cancel);
        } finally {
            cancelling = false;
            cancel.recycle();
        }
    }

    private static void finish(View window) {
        boolean goesBack = armed;
        boolean keyboard = keyboardAtStart;
        long since = startedAt;
        ChatHeadBackIndicator badge = indicator;
        indicator = null;
        forget();
        if (badge != null) {
            // The chat stays when the swipe misses or only closes the keyboard. Otherwise the badge goes with it.
            if (goesBack && !keyboard) badge.remove();
            else badge.fadeOut();
        }
        if (!goesBack) return;
        WeakReference<View> ref = new WeakReference<>(window);
        if (pending != null) MAIN.removeCallbacks(pending);
        // Once this touch is through the window, so Messenger never closes the chat in the middle of it.
        pending = () -> {
            pending = null;
            try {
                goBack(ref.get(), since, keyboard);
            } catch (Throwable error) {
                Settings.hookFailedPrivately(KEY, "Couldn't go back in a chat head", error);
            }
        };
        MAIN.post(pending);
    }

    private static void goBack(View window, long since, boolean keyboard) {
        // Already closed, or the system sent a back for this swipe after all.
        if (!isOpen(window) || systemBackAt >= since) return;
        if (keyboard) {
            // A back closes the keyboard first. If it's gone by now, that was this swipe's back.
            if (!keyboardShown(window)) return;
            InputMethodManager input = window.getContext().getSystemService(InputMethodManager.class);
            if (input != null) input.hideSoftInputFromWindow(window.getWindowToken(), 0);
        } else {
            sendBack(window);
        }
        dropBackUntil = SystemClock.uptimeMillis() + LATE_BACK_DROP_MS;
    }

    /** Messenger goes back on the key's release, and only when it saw the press. */
    private static void sendBack(View window) {
        long now = SystemClock.uptimeMillis();
        KeyEvent press = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_FROM_SYSTEM | KeyEvent.FLAG_VIRTUAL_HARD_KEY,
            InputDevice.SOURCE_KEYBOARD);
        sending = true;
        try {
            window.dispatchKeyEvent(press);
            window.dispatchKeyEvent(KeyEvent.changeAction(press, KeyEvent.ACTION_UP));
        } finally {
            sending = false;
        }
    }

    private static void tick(View window, boolean goesBack) {
        int feedback;
        if (Build.VERSION.SDK_INT >= 34) {
            feedback = goesBack ? HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
                : HapticFeedbackConstants.GESTURE_THRESHOLD_DEACTIVATE;
        } else {
            feedback = goesBack ? HapticFeedbackConstants.VIRTUAL_KEY : HapticFeedbackConstants.CLOCK_TICK;
        }
        window.performHapticFeedback(feedback);
    }

    /** Stops watching the swipe and takes its badge down. What was taken from Messenger stays taken. */
    private static void forget() {
        swiping = new WeakReference<>(null);
        armed = false;
        if (indicator != null) indicator.remove();
        indicator = null;
    }

    /**
     * Whether the chat is open in this window. Messenger keeps the window for the next time instead of closing it: it
     * makes it untouchable, and moves it far off the side of the screen.
     */
    static boolean isOpen(View window) {
        if (window == null || !window.isAttachedToWindow() || window.getVisibility() != View.VISIBLE) return false;
        ViewGroup.LayoutParams raw = window.getLayoutParams();
        if (!(raw instanceof WindowManager.LayoutParams)) return false;
        WindowManager.LayoutParams params = (WindowManager.LayoutParams) raw;
        return (params.flags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0 && Math.abs(params.x) < window.getWidth();
    }

    /**
     * Whether Messenger keeps this point out of the system's back swipe. It does for the chat head pictures, which are
     * dragged from the edge themselves.
     */
    static boolean keptFromBack(View view, int x, int y) {
        if (Build.VERSION.SDK_INT < 29 || view.getVisibility() != View.VISIBLE) return false;
        java.util.List<Rect> kept = view.getSystemGestureExclusionRects();
        if (!kept.isEmpty()) {
            int[] at = new int[2];
            view.getLocationInWindow(at);
            for (Rect rect : kept) {
                if (rect != null && rect.contains(x - at[0], y - at[1])) return true;
            }
        }
        if (!(view instanceof ViewGroup)) return false;
        ViewGroup group = (ViewGroup) view;
        for (int i = 0; i < group.getChildCount(); i++) {
            if (keptFromBack(group.getChildAt(i), x, y)) return true;
        }
        return false;
    }

    private static boolean keyboardShown(View window) {
        if (Build.VERSION.SDK_INT < 30) return false;
        WindowInsets insets = window.getRootWindowInsets();
        return insets != null && insets.isVisible(WindowInsets.Type.ime());
    }

    private static int[] systemGestureArea(View window) {
        if (Build.VERSION.SDK_INT < 30) return null;
        int bottom = 0;
        WindowInsets insets = window.getRootWindowInsets();
        if (insets != null) {
            Insets sides = insets.getInsets(WindowInsets.Type.systemGestures());
            bottom = Math.max(sides.bottom, insets.getInsets(WindowInsets.Type.mandatorySystemGestures()).bottom);
            if (sides.left > 0 || sides.right > 0) return new int[] {sides.left, sides.right, bottom};
        }
        if (!gestureNavigation(window.getContext().getContentResolver())) return null;
        int edge = Math.round(FALLBACK_EDGE_DP * window.getResources().getDisplayMetrics().density);
        return new int[] {edge, edge, Math.max(bottom, edge)};
    }

    /** Android's own setting for gesture navigation, then the one MIUI and HyperOS have kept from before it. */
    static boolean gestureNavigation(ContentResolver resolver) {
        try {
            if (android.provider.Settings.Secure.getInt(resolver, "navigation_mode", -1) == 2) return true;
        } catch (SecurityException ignored) {
            // Not readable on this phone.
        }
        try {
            return android.provider.Settings.Global.getInt(resolver, "force_fsg_nav_bar", 0) == 1;
        } catch (SecurityException ignored) {
            return false;
        }
    }

    static void resetForTests() {
        if (pending != null) MAIN.removeCallbacks(pending);
        pending = null;
        forget();
        holding = false;
        cancelling = false;
        sending = false;
        systemBackAt = -1;
        dropBackUntil = -1;
        gestureArea = SYSTEM_GESTURE_AREA;
    }
}
