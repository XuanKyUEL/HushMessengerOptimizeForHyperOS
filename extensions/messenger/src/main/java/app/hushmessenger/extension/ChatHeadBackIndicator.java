package app.hushmessenger.extension;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.view.View;

/**
 * The badge [ChatHeadBack] shows during a back swipe, drawn over the chat since the system draws none there. A round
 * badge with an arrow comes out of the edge with the finger and follows it up and down. It grows and its arrow firms
 * up once letting go will go back, which is also when the phone ticks.
 */
final class ChatHeadBackIndicator extends Drawable {
    static final long FADE_MS = 150;

    private static final float RADIUS_DP = 20f;
    private static final float ARMED_SCALE = 1.12f;
    /** Between the edge and the badge once it's all the way out. */
    private static final float GAP_DP = 12f;
    private static final float ARROW_DP = 6.5f;
    private static final float STROKE_DP = 2.5f;
    private static final int FILL = 0xE6303134;

    private final View window;
    private final boolean fromLeft;
    private final float density;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arrow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();

    private float y;
    float progress;
    boolean armed;
    boolean attached = true;
    private int alpha = 255;
    private ValueAnimator fade;

    ChatHeadBackIndicator(View window, boolean fromLeft) {
        this.window = window;
        this.fromLeft = fromLeft;
        density = window.getResources().getDisplayMetrics().density;
        arrow.setStyle(Paint.Style.STROKE);
        arrow.setStrokeCap(Paint.Cap.ROUND);
        arrow.setStrokeJoin(Paint.Join.ROUND);
        arrow.setStrokeWidth(STROKE_DP * density);
        setBounds(0, 0, window.getWidth(), window.getHeight());
        window.getOverlay().add(this);
    }

    /** Moves the badge to the finger's height, out from the edge by how far the swipe is towards going back. */
    void update(float y, float progress, boolean armed) {
        this.y = y;
        this.progress = Math.max(0f, Math.min(1f, progress));
        this.armed = armed;
        setBounds(0, 0, window.getWidth(), window.getHeight());
        invalidateSelf();
    }

    void fadeOut() {
        if (progress <= 0f) {
            remove();
            return;
        }
        fade = ValueAnimator.ofInt(alpha, 0);
        fade.setDuration(FADE_MS);
        fade.addUpdateListener(animation -> {
            alpha = (Integer) animation.getAnimatedValue();
            invalidateSelf();
        });
        fade.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                remove();
            }
        });
        fade.start();
    }

    void remove() {
        if (!attached) return;
        attached = false;
        if (fade != null) fade.cancel();
        window.getOverlay().remove(this);
    }

    @Override public void draw(Canvas canvas) {
        if (progress <= 0f || alpha <= 0) return;
        float radius = RADIUS_DP * density * (armed ? ARMED_SCALE : 1f);
        // Leaves the edge quickly, then settles.
        float out = 1f - (1f - progress) * (1f - progress);
        float travel = (2f * radius + GAP_DP * density) * out;
        float cx = fromLeft ? travel - radius : getBounds().width() + radius - travel;
        float cy = Math.max(radius, Math.min(getBounds().height() - radius, y));

        float strength = (armed ? 1f : 0.6f + 0.3f * progress) * alpha / 255f;
        fill.setColor(FILL);
        fill.setAlpha(Math.round(Color.alpha(FILL) * strength));
        canvas.drawCircle(cx, cy, radius, fill);

        // The arrow points at the edge the swipe came from.
        float size = ARROW_DP * density * (armed ? 1f : 0.85f);
        float half = fromLeft ? size * 0.5f : -size * 0.5f;
        path.reset();
        path.moveTo(cx + half, cy - size);
        path.lineTo(cx - half, cy);
        path.lineTo(cx + half, cy + size);
        arrow.setColor(Color.WHITE);
        arrow.setAlpha(Math.round(255 * strength));
        canvas.drawPath(path, arrow);
    }

    /** The badge fades itself. */
    @Override public void setAlpha(int alpha) {}

    @Override public void setColorFilter(ColorFilter colorFilter) {}

    @SuppressWarnings("deprecation")
    @Override public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
