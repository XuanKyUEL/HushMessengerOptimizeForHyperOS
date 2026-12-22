package app.hushmessenger.extension;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30, 34, 36}, qualifiers = "w400dp-h800dp-mdpi")
public class ChatHeadBackTest {
    /**
     * Messenger's ChatHeadsFullView with the patch's hooks in: the extension sees each key and touch first. It goes back
     * the way Messenger does, on the release of a back key it saw pressed.
     */
    static class ChatWindow extends FrameLayout {
        final List<Integer> touches = new ArrayList<>();
        final List<Integer> feedback = new ArrayList<>();
        int backs;
        WindowInsets insets;
        RuntimeException broken;

        ChatWindow(Context context) {
            super(context);
        }

        @Override public boolean dispatchTouchEvent(MotionEvent event) {
            if (ChatHeadBack.touch(this, event)) return true;
            touches.add(event.getActionMasked());
            if (broken != null) throw broken;
            return true;
        }

        @Override public boolean dispatchKeyEvent(KeyEvent event) {
            if (ChatHeadBack.key(this, event)) return true;
            return event.dispatch(this, getKeyDispatcherState(), this);
        }

        @Override public boolean onKeyDown(int code, KeyEvent event) {
            if (code != KeyEvent.KEYCODE_BACK) return false;
            event.startTracking();
            return true;
        }

        @Override public boolean onKeyUp(int code, KeyEvent event) {
            if (code != KeyEvent.KEYCODE_BACK || !event.isTracking() || event.isCanceled()) return false;
            backs++;
            return true;
        }

        @Override public WindowInsets getRootWindowInsets() {
            return insets != null ? insets : super.getRootWindowInsets();
        }

        @Override public boolean performHapticFeedback(int constant) {
            feedback.add(constant);
            return true;
        }
    }

    private static final int WIDTH = 400;
    private static final int HEIGHT = 800;

    private Application app;
    private ChatWindow window;
    private WindowManager manager;
    private long time;

    @Before public void setUp() {
        app = RuntimeEnvironment.getApplication();
        Settings.initialize(app);
        Settings.preferences.edit().clear().commit();
        CrashGuard.resetForTests();
        HostScreens.started = true;
        HostScreens.failed = false;
        Settings.hookErrors.clear();
        ChatHeadBack.resetForTests();
        ChatHeadBack.gestureArea = view -> new int[] {24, 24, 24};
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        manager = activity.getWindowManager();
        window = new ChatWindow(activity);
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(WIDTH, HEIGHT,
            WindowManager.LayoutParams.TYPE_APPLICATION, 0, PixelFormat.TRANSLUCENT);
        manager.addView(window, params);
        ShadowLooper.idleMainLooper();
        window.measure(View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY));
        window.layout(0, 0, WIDTH, HEIGHT);
        assertTrue(ChatHeadBack.isOpen(window));
    }

    @After public void tearDown() {
        ChatHeadBack.resetForTests();
        Settings.hookErrors.clear();
        Settings.hookErrorLogged.clear();
    }

    private boolean send(int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(0, time += 16, action, x, y, 0);
        try {
            return window.dispatchTouchEvent(event);
        } finally {
            event.recycle();
        }
    }

    /** A swipe in five moves, let go at the end. */
    private void swipe(float fromX, float fromY, float toX, float toY) {
        send(MotionEvent.ACTION_DOWN, fromX, fromY);
        for (int i = 1; i <= 5; i++) send(MotionEvent.ACTION_MOVE, fromX + (toX - fromX) * i / 5, fromY + (toY - fromY) * i / 5);
        send(MotionEvent.ACTION_UP, toX, toY);
        ShadowLooper.idleMainLooper();
    }

    private void systemBack() {
        window.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK));
        window.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK));
    }

    private void keyboard(boolean shown) {
        window.insets = new WindowInsets.Builder().setVisible(WindowInsets.Type.ime(), shown).build();
    }

    @Test public void aSwipeInFromEitherEdgeGoesBackOnce() {
        swipe(2, 300, 90, 310);
        assertEquals(1, window.backs);
        swipe(WIDTH - 2, 300, WIDTH - 90, 310);
        assertEquals(2, window.backs);
        assertTrue(Settings.hookErrors.isEmpty());
    }

    /** Messenger's swipe to reply starts at a touch slop, so its gesture has to end before that. */
    @Test public void messengerIsToldTheSwipeIsOverAndGetsNoneOfTheRest() {
        send(MotionEvent.ACTION_DOWN, 2, 300);
        send(MotionEvent.ACTION_MOVE, 5, 300);
        send(MotionEvent.ACTION_MOVE, 16, 300);
        assertEquals(Arrays.asList(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_CANCEL), window.touches);
        send(MotionEvent.ACTION_MOVE, 80, 300);
        send(MotionEvent.ACTION_UP, 80, 300);
        assertEquals(3, window.touches.size());
        // The next touch is Messenger's again.
        send(MotionEvent.ACTION_DOWN, 200, 300);
        assertEquals(Integer.valueOf(MotionEvent.ACTION_DOWN), window.touches.get(3));
    }

    @Test public void tapsVerticalDragsAndTheMiddleOfTheChatStayMessengers() {
        swipe(2, 300, 3, 301);
        swipe(2, 300, 40, 500);
        swipe(200, 300, 320, 300);
        swipe(2, HEIGHT - 5, 90, HEIGHT - 5);
        assertEquals(0, window.backs);
        assertFalse("Nothing was taken from Messenger", window.touches.contains(MotionEvent.ACTION_CANCEL));
    }

    @Test public void aSwipeThatSlidesBackDoesntGoBack() {
        send(MotionEvent.ACTION_DOWN, 2, 300);
        send(MotionEvent.ACTION_MOVE, 60, 300);
        assertTrue(ChatHeadBack.indicator.armed);
        send(MotionEvent.ACTION_MOVE, 20, 300);
        assertFalse(ChatHeadBack.indicator.armed);
        send(MotionEvent.ACTION_UP, 20, 300);
        ShadowLooper.idleMainLooper();
        assertEquals(0, window.backs);
        assertEquals("One tick each way over the line", 2, window.feedback.size());
    }

    @Test public void theBadgeFollowsTheSwipeAndLeavesWithIt() {
        send(MotionEvent.ACTION_DOWN, 2, 300);
        assertNull(ChatHeadBack.indicator);
        send(MotionEvent.ACTION_MOVE, 22, 300);
        ChatHeadBackIndicator badge = ChatHeadBack.indicator;
        assertTrue(badge.progress > 0f && badge.progress < 1f);
        send(MotionEvent.ACTION_MOVE, 90, 300);
        assertEquals(1f, badge.progress, 0f);
        assertTrue(badge.attached);
        send(MotionEvent.ACTION_UP, 90, 300);
        assertFalse(badge.attached);
        assertNull(ChatHeadBack.indicator);
    }

    /** The system cancels the window's touches when it takes the swipe, and only it knows how that swipe ends. */
    @Test public void aSwipeTheSystemTakesIsLeftToIt() {
        send(MotionEvent.ACTION_DOWN, 2, 300);
        send(MotionEvent.ACTION_MOVE, 30, 300);
        ChatHeadBackIndicator badge = ChatHeadBack.indicator;
        send(MotionEvent.ACTION_CANCEL, 30, 300);
        assertFalse(badge.attached);
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
        assertEquals(0, window.backs);
        systemBack();
        assertEquals(1, window.backs);
    }

    @Test public void aLateSystemBackForTheSameSwipeIsDropped() {
        swipe(2, 300, 90, 300);
        assertEquals(1, window.backs);
        systemBack();
        assertEquals("One swipe, one back", 1, window.backs);
        systemBack();
        assertEquals("The next back is a new one", 2, window.backs);
    }

    @Test public void aBackLongAfterTheSwipeCounts() {
        swipe(2, 300, 90, 300);
        ShadowLooper.idleMainLooper(ChatHeadBack.LATE_BACK_DROP_MS + 1, java.util.concurrent.TimeUnit.MILLISECONDS);
        systemBack();
        assertEquals(2, window.backs);
    }

    @Test public void aSystemBackDuringTheSwipeIsTheOnlyOne() {
        send(MotionEvent.ACTION_DOWN, 2, 300);
        send(MotionEvent.ACTION_MOVE, 90, 300);
        systemBack();
        send(MotionEvent.ACTION_UP, 90, 300);
        ShadowLooper.idleMainLooper();
        assertEquals(1, window.backs);
    }

    @Test public void withTheKeyboardUpOnlyTheKeyboardCloses() {
        keyboard(true);
        swipe(2, 300, 90, 300);
        assertEquals(0, window.backs);
        keyboard(false);
        ShadowLooper.idleMainLooper(ChatHeadBack.LATE_BACK_DROP_MS + 1, java.util.concurrent.TimeUnit.MILLISECONDS);
        swipe(2, 300, 90, 300);
        assertEquals(1, window.backs);
    }

    /** Messenger keeps its chat head pictures out of the system's back swipe, since they're dragged from the edge. */
    @Test public void aChatHeadPictureAtTheEdgeCanStillBeDragged() {
        FrameLayout heads = new FrameLayout(window.getContext());
        window.addView(heads, new FrameLayout.LayoutParams(WIDTH, 80));
        window.measure(View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY));
        window.layout(0, 0, WIDTH, HEIGHT);
        heads.setTranslationY(40);
        heads.setSystemGestureExclusionRects(Collections.singletonList(new Rect(WIDTH - 60, 0, WIDTH, 60)));
        swipe(WIDTH - 2, 70, WIDTH - 90, 70);
        assertEquals(0, window.backs);
        assertFalse(window.touches.contains(MotionEvent.ACTION_CANCEL));
        swipe(WIDTH - 2, 130, WIDTH - 90, 130);
        assertEquals("Below the picture it's a back swipe", 1, window.backs);
        heads.setVisibility(View.GONE);
        swipe(WIDTH - 2, 70, WIDTH - 90, 70);
        assertEquals("A hidden picture keeps nothing", 2, window.backs);
    }

    @Test public void twoFingersAreNotABackSwipe() {
        send(MotionEvent.ACTION_DOWN, 2, 300);
        send(MotionEvent.ACTION_MOVE, 5, 300);
        send(MotionEvent.ACTION_POINTER_DOWN, 5, 300);
        send(MotionEvent.ACTION_MOVE, 90, 300);
        send(MotionEvent.ACTION_UP, 90, 300);
        ShadowLooper.idleMainLooper();
        assertEquals(0, window.backs);
        assertNull(ChatHeadBack.indicator);
    }

    /** Messenger hides the window by moving it off screen, or closes it, between the swipe and the back. */
    @Test public void aChatThatClosedByItselfGetsNoBack() {
        WindowManager.LayoutParams params = (WindowManager.LayoutParams) window.getLayoutParams();
        send(MotionEvent.ACTION_DOWN, 2, 300);
        send(MotionEvent.ACTION_MOVE, 90, 300);
        send(MotionEvent.ACTION_UP, 90, 300);
        params.x = 10_000;
        assertFalse(ChatHeadBack.isOpen(window));
        ShadowLooper.idleMainLooper();
        assertEquals(0, window.backs);
        params.x = 0;
        params.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        assertFalse(ChatHeadBack.isOpen(window));
        params.flags = 0;
        assertTrue(ChatHeadBack.isOpen(window));
        manager.removeViewImmediate(window);
        assertFalse(ChatHeadBack.isOpen(window));
    }

    @Test public void pausedOrInSafeModeNothingIsTaken() {
        for (String state : new String[] {"paused", "safe_mode"}) {
            Settings.preferences.edit().clear().putBoolean(state, true).commit();
            CrashGuard.resetForTests();
            CrashGuard.onProcessStart(app);
            swipe(2, 300, 90, 300);
            assertEquals(state, 0, window.backs);
            assertFalse(state, window.touches.contains(MotionEvent.ACTION_CANCEL));
        }
    }

    /** HyperOS tells a window over other apps of no gesture area, so the phone's own setting says whether to look. */
    @Test public void withoutAGestureAreaTheNavigationSettingDecides() {
        ChatHeadBack.gestureArea = ChatHeadBack.SYSTEM_GESTURE_AREA;
        window.insets = new WindowInsets.Builder().build();
        swipe(2, 300, 90, 300);
        assertEquals("Navigation buttons", 0, window.backs);
        android.provider.Settings.Global.putInt(app.getContentResolver(), "force_fsg_nav_bar", 1);
        swipe(2, 300, 90, 300);
        assertEquals("MIUI's setting", 1, window.backs);
        android.provider.Settings.Global.putInt(app.getContentResolver(), "force_fsg_nav_bar", 0);
        android.provider.Settings.Secure.putInt(app.getContentResolver(), "navigation_mode", 2);
        swipe(2, 300, 90, 300);
        assertEquals("Android's setting", 2, window.backs);
        swipe(30, 300, 130, 300);
        assertEquals("Outside the edge", 2, window.backs);
        window.insets = new WindowInsets.Builder()
            .setInsets(WindowInsets.Type.systemGestures(), android.graphics.Insets.of(40, 0, 40, 0)).build();
        swipe(30, 300, 130, 300);
        assertEquals("The window's own gesture area", 3, window.backs);
    }

    @Test public void aFailureLeavesTheTouchesToMessenger() {
        ChatHeadBack.gestureArea = view -> {
            throw new IllegalStateException("private");
        };
        swipe(2, 300, 90, 300);
        assertEquals(0, window.backs);
        assertEquals(7, window.touches.size());
        assertTrue(Settings.hookErrors.containsKey(ChatHeadBack.KEY));
        assertFalse(Settings.hookErrors.get(ChatHeadBack.KEY).contains("private"));
    }

    /** Once Messenger was told its gesture is over, a failure can't hand it the rest of that gesture. */
    @Test public void aFailureInTheMiddleKeepsTheRestOfATakenSwipe() {
        send(MotionEvent.ACTION_DOWN, 2, 300);
        window.broken = new IllegalStateException("private");
        assertTrue(send(MotionEvent.ACTION_MOVE, 40, 300));
        window.broken = null;
        assertTrue(send(MotionEvent.ACTION_UP, 90, 300));
        ShadowLooper.idleMainLooper();
        assertEquals(0, window.backs);
        assertEquals(Arrays.asList(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), window.touches);
        assertTrue(Settings.hookErrors.containsKey(ChatHeadBack.KEY));
    }

    /** Before Android 11 a window can't tell where the gesture area is, and HyperOS doesn't go back that far. */
    @Test @Config(sdk = 28) public void onAndroid9NothingIsTaken() {
        ChatHeadBack.gestureArea = ChatHeadBack.SYSTEM_GESTURE_AREA;
        android.provider.Settings.Secure.putInt(app.getContentResolver(), "navigation_mode", 2);
        swipe(2, 300, 90, 300);
        assertEquals(0, window.backs);
        assertFalse(ChatHeadBack.keptFromBack(window, 2, 300));
        assertTrue(Settings.hookErrors.isEmpty());
    }
}
