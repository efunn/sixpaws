package local.blackwall.sixpaws;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.Shader;
import android.os.Build;
import android.os.SystemClock;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.widget.OverScroller;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A vertical strip of curve presets, each drawn as a small picture of its
 * curves. Whichever is in the middle is the one in use, also while scrolling.
 * Tiles shrink and fade away from the middle to show that. Swiping a tile
 * sideways deletes it. A + tile above the newest one starts a new preset.
 */
public final class PresetCarouselView extends View {
    public interface Listener {
        void onPicked(String preset);

        boolean canDelete(String preset);

        void onSwipedAway(String preset);

        void onAddTapped();
    }

    private static final int SETTLE_MS = 220;
    private static final int SLIDE_OUT_MS = 350;
    private static final int ADD_FADE_MS = 150;
    private static final int END_FADE_DP = 32;
    /** Shortest time between picks, so a fast scroll past very different
     * presets can't flash the whole picture more than 3 times a second (one
     * flash is a change and a change back). */
    private static final int MIN_PICK_INTERVAL_MS = 170;

    private final List<String> presets = new ArrayList<>();
    private final List<Curves> pictures = new ArrayList<>();
    /** The one in the middle. */
    private int selected = 0;
    private String lastPicked;
    private long lastPickTime = 0;
    private boolean pickWaiting = false;
    private final Runnable pickSelected = this::pickSelected;
    private Listener listener;

    /** Scroll position in pixels: 0 has the first preset in the middle. */
    private float offset = 0f;
    private boolean showAdd = false;
    private float addOpacity = 0f;
    private final ValueAnimator addFade = ValueAnimator.ofFloat(0f, 1f);
    private int settlingOn = -1;

    private static final int UNDECIDED = 0;
    private static final int SCROLLING = 1;
    private static final int SWIPING = 2;
    /** What the finger that's down is doing. */
    private int drag = UNDECIDED;
    /** The tile being swiped sideways, or -1 if that one can't be deleted. */
    private int swiped = -1;
    private float swipeX = 0f;
    /** A deleted tile still sliding out, or null. */
    private Curves leaving;
    private float leavingTop;
    private float leavingX;
    private float leavingAway;
    private boolean leavingSelected;
    /** Pixels per second sideways when it was let go. */
    private float leavingSpeed;
    /** 0 when let go, 1 when gone. */
    private float leavingProgress;
    private VelocityTracker velocity;
    private final Paint endFadePaint = new Paint();
    private final ValueAnimator slideOut = ValueAnimator.ofFloat(0f, 1f);

    private final float density;
    private final float tile;
    private final float spacing;
    private final Paint framePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint curvePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final OverScroller scroller;
    private final GestureDetector gestures;

    public PresetCarouselView(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        tile = 48 * density;
        spacing = 56 * density;
        framePaint.setStyle(Paint.Style.STROKE);
        framePaint.setColor(Color.WHITE);
        framePaint.setShadowLayer(2 * density, 0f, 0f, Color.BLACK);
        fillPaint.setColor(Color.argb(110, 0, 0, 0));
        curvePaint.setStyle(Paint.Style.STROKE);
        curvePaint.setStrokeWidth(1.5f * density);
        // Keeps only what is under the solid part of the gradient.
        endFadePaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
        // No layer of its own, which would cut off a tile sliding out sideways.
        // The whole curve panel has one instead.
        addFade.setDuration(ADD_FADE_MS);
        addFade.addUpdateListener(animation -> {
            addOpacity = (float) animation.getAnimatedValue();
            invalidate();
        });
        slideOut.setDuration(SLIDE_OUT_MS);
        slideOut.setInterpolator(null); // Steady, so progress is just time.
        slideOut.addUpdateListener(animation -> {
            leavingProgress = animation.getAnimatedFraction();
            if (leavingProgress >= 1f) {
                leaving = null;
            }
            invalidate();
        });

        scroller = new OverScroller(context);
        gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                float movedX = e2.getX() - e1.getX();
                if (drag == UNDECIDED) {
                    drag = Math.abs(movedX) > Math.abs(e2.getY() - e1.getY()) ? SWIPING : SCROLLING;
                    if (drag == SWIPING) {
                        int index = indexAt(e1.getY());
                        swiped = index >= 0 && listener.canDelete(presets.get(index)) ? index : -1;
                    }
                }
                if (drag == SWIPING) {
                    swipeX = movedX;
                    invalidate();
                    return true;
                }
                moveTo(Math.max(0f, Math.min(offset + dy, maxOffset())));
                return true;
            }

            @Override
            public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                if (drag == SWIPING) {
                    return true; // onTouchEvent handles letting go of these.
                }
                settleOn(Math.round((offset - vy * 0.15f) / spacing));
                return true;
            }

            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                int index = indexAt(e.getY());
                if (showAdd && positionAt(e.getY()) == -1) {
                    listener.onAddTapped();
                } else if (index >= 0) {
                    settleOn(index);
                }
                return true;
            }
        });
        gestures.setIsLongpressEnabled(false);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    /** Shows these presets with the given one in the middle. */
    public void setPresets(List<String> newPresets, String current) {
        if (!presets.equals(newPresets)) {
            presets.clear();
            presets.addAll(newPresets);
            pictures.clear();
            for (String preset : newPresets) {
                pictures.add(Curves.decode(preset));
            }
        }
        swiped = -1;
        removeCallbacks(pickSelected);
        pickWaiting = false;
        lastPicked = current;
        int index = Math.max(0, presets.indexOf(current));
        if (settlingOn == index && selected < presets.size()) {
            invalidate();
            return; // Already on its way there.
        }
        scroller.forceFinished(true);
        settlingOn = -1;
        selected = index;
        offset = selected * spacing;
        invalidate();
    }

    public void setShowAdd(boolean showAdd) {
        if (this.showAdd != showAdd) {
            this.showAdd = showAdd;
            addFade.cancel();
            addFade.setFloatValues(addOpacity, showAdd ? 1f : 0f);
            addFade.start();
        }
    }

    /** Slides the strip down one place, bringing a newly added first preset in
     * from where the + was. */
    public void slideInNewest() {
        if (presets.size() > 1) {
            selected = 1;
            offset = spacing;
            settleOn(0);
        }
    }

    private void moveTo(float newOffset) {
        offset = newOffset;
        invalidate();
        int middle = Math.round(offset / spacing);
        if (middle == selected) {
            return;
        }
        selected = middle;
        if (!pickWaiting) {
            pickWaiting = true;
            postDelayed(pickSelected, Math.max(0,
                    lastPickTime + MIN_PICK_INTERVAL_MS - SystemClock.uptimeMillis()));
        }
    }

    private void pickSelected() {
        pickWaiting = false;
        String preset = presets.get(selected);
        if (!preset.equals(lastPicked)) {
            lastPicked = preset;
            lastPickTime = SystemClock.uptimeMillis();
            listener.onPicked(preset);
        }
    }

    private float maxOffset() {
        return Math.max(0, presets.size() - 1) * spacing;
    }

    /** Which place in the strip this is; -1 is the one above the first preset. */
    private int positionAt(float y) {
        return Math.round((offset + y - getHeight() / 2f) / spacing);
    }

    private int indexAt(float y) {
        int index = positionAt(y);
        return index >= 0 && index < presets.size() ? index : -1;
    }

    private void settleOn(int index) {
        settlingOn = Math.max(0, Math.min(index, presets.size() - 1));
        int from = Math.round(offset);
        scroller.startScroll(0, from, 0, Math.round(settlingOn * spacing) - from, SETTLE_MS);
        postInvalidateOnAnimation();
    }

    @Override
    public void computeScroll() {
        if (settlingOn < 0) {
            return;
        }
        if (scroller.computeScrollOffset()) {
            moveTo(scroller.getCurrY());
            postInvalidateOnAnimation();
            return;
        }
        int index = settlingOn;
        settlingOn = -1;
        moveTo(index * spacing);
        // Touching the strip while a new preset slides in can stop it on another
        // one. Does nothing if this one is already in use.
        if (!pickWaiting) {
            pickWaiting = true;
            post(pickSelected);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            scroller.forceFinished(true);
            settlingOn = -1;
            drag = UNDECIDED;
            swiped = -1;
            swipeX = 0f;
        }
        if (velocity == null) {
            velocity = VelocityTracker.obtain();
        }
        velocity.addMovement(event);
        gestures.onTouchEvent(event);
        if (drag == SWIPING && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) {
            velocity.computeCurrentVelocity(1000);
            float speed = velocity.getXVelocity();
            boolean flicked = Math.abs(speed) > 600 * density;
            boolean onward = speed * swipeX > 0f;
            // A flick decides it: onward deletes, back toward the column keeps.
            boolean away = action == MotionEvent.ACTION_UP && swiped >= 0
                    && (flicked ? onward : Math.abs(swipeX) > tile / 2f);
            String preset = away ? presets.get(swiped) : null;
            if (away) {
                slideOut(swiped, speed);
            }
            drag = UNDECIDED;
            swiped = -1;
            swipeX = 0f;
            invalidate();
            if (away) {
                listener.onSwipedAway(preset);
            }
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            velocity.recycle();
            velocity = null;
            if (settlingOn < 0) {
                settleOn(Math.round(offset / spacing));
            }
        }
        return true;
    }

    /** Swiping sideways this close to the edge would otherwise be Android's back
     * gesture. Android only allows this for 200dp of an edge. */
    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        float fade = Math.min(0.25f, END_FADE_DP * density / Math.max(1, getHeight()));
        endFadePaint.setShader(new LinearGradient(0, 0, 0, getHeight(),
                new int[]{Color.TRANSPARENT, Color.BLACK, Color.BLACK, Color.TRANSPARENT},
                new float[]{0f, fade, 1f - fade, 1f}, Shader.TileMode.CLAMP));
        if (Build.VERSION.SDK_INT >= 29) {
            int middle = getHeight() / 2;
            int half = Math.min(middle, (int) (100 * density));
            setSystemGestureExclusionRects(Collections.singletonList(
                    new Rect(0, middle - half, getWidth(), middle + half)));
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        // Tiles can slide out sideways, but fade at the top and bottom. The fade
        // needs a layer to itself, only paid for while something here moves.
        float reach = swipeFadeDistance();
        canvas.saveLayer(-reach, 0, getWidth() + reach, getHeight(), null);
        if (addOpacity > 0f) {
            float fromMiddle = -spacing - offset;
            drawTile(canvas, null, getHeight() / 2f + fromMiddle - tile / 2f, 0f, away(fromMiddle), false, addOpacity);
        }
        for (int i = 0; i < pictures.size(); i++) {
            float fromMiddle = i * spacing - offset;
            float top = getHeight() / 2f + fromMiddle - tile / 2f;
            if (top > getHeight() || top + tile < 0) {
                continue;
            }
            drawTile(canvas, pictures.get(i), top, i == swiped ? swipeX : 0f, away(fromMiddle), i == selected, 1f);
        }
        if (leaving != null) {
            // Carries on at the speed it was let go, gradually slowing.
            float seconds = leavingProgress * SLIDE_OUT_MS / 1000f;
            float slowing = 0.25f;
            float moved = leavingSpeed * slowing * (1f - (float) Math.exp(-seconds / slowing));
            drawTile(canvas, leaving, leavingTop, leavingX + moved, leavingAway, leavingSelected,
                    1f - leavingProgress);
        }
        canvas.drawRect(-reach, 0, getWidth() + reach, getHeight(), endFadePaint);
        canvas.restore();
    }

    /** 0 for a tile in the middle, 1 for one at the far end. */
    private float away(float fromMiddle) {
        return Math.min(1f, Math.abs(fromMiddle) / (2 * spacing));
    }

    /** Draws a + if there are no curves. */
    private void drawTile(Canvas canvas, Curves curves, float top, float shift, float away,
                          boolean isSelected, float opacity) {
        float left = (getWidth() - tile) / 2f;
        float corner = 8 * density;
        float scale = 1.1f - 0.4f * away;
        float faded = Math.max(0f, 1f - Math.abs(shift) / swipeFadeDistance());
        int alpha = Math.round(255 * (1f - 0.6f * away) * faded * opacity);
        // The dark parts go first as a tile is swiped, or they look like smoke.
        int dark = Math.round(alpha * Math.max(0f, 1f - Math.abs(shift) / tile) * opacity);
        canvas.save();
        canvas.translate(shift, 0f);
        canvas.scale(scale, scale, getWidth() / 2f, top + tile / 2f);
        fillPaint.setAlpha(dark * 110 / 255);
        // At 255 Android would use the paint's strength instead of this one.
        framePaint.setShadowLayer(2 * density, 0f, 0f, Color.argb(Math.min(254, dark), 0, 0, 0));
        framePaint.setStrokeWidth((isSelected ? 3f : 1.25f) * density);
        framePaint.setAlpha(alpha);
        canvas.drawRoundRect(left, top, left + tile, top + tile, corner, corner, fillPaint);
        canvas.drawRoundRect(left, top, left + tile, top + tile, corner, corner, framePaint);
        if (curves != null) {
            drawCurves(canvas, curves, left, top, alpha);
        } else {
            float cx = left + tile / 2f;
            float cy = top + tile / 2f;
            float arm = 9 * density;
            framePaint.setStrokeWidth(2.5f * density);
            canvas.drawLine(cx - arm, cy, cx + arm, cy, framePaint);
            canvas.drawLine(cx, cy - arm, cx, cy + arm, framePaint);
        }
        canvas.restore();
    }

    private float swipeFadeDistance() {
        return 4 * tile;
    }

    /** Lets a deleted tile finish sliding out. It's only a picture: the preset
     * is already gone from the list. */
    private void slideOut(int index, float speed) {
        float fromMiddle = index * spacing - offset;
        leaving = pictures.get(index);
        leavingTop = getHeight() / 2f + fromMiddle - tile / 2f;
        leavingX = swipeX;
        leavingAway = away(fromMiddle);
        leavingSelected = index == selected;
        leavingSpeed = speed;
        leavingProgress = 0f;
        slideOut.start();
    }

    private void drawCurves(Canvas canvas, Curves curves, float left, float top, int alpha) {
        float inset = 7 * density;
        float size = tile - 2 * inset;
        // Master last, on top.
        for (int c = Curves.CHANNELS - 1; c >= 0; c--) {
            path.reset();
            for (int x = 0; x <= 255; x += 5) {
                float px = left + inset + x / 255f * size;
                float py = top + inset + (255 - curves.smooth[c][x]) / 255f * size;
                if (x == 0) {
                    path.moveTo(px, py);
                } else {
                    path.lineTo(px, py);
                }
            }
            curvePaint.setColor(CurveEditorView.channelColor(c));
            curvePaint.setAlpha(alpha);
            canvas.drawPath(path, curvePaint);
        }
    }
}
