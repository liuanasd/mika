package org.mikaqacheck.v36landscape;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.TextView;

/** Independent public game-style surface; neither loading nor Help is a native action. */
public final class LoadingActivity extends Activity {
    static final String TAG = "MikaLandscapeQA";
    private static final long READY_DELAY_MS = 7200L;
    private GameSurface surface;

    static void edge(Activity host) {
        if (Build.VERSION.SDK_INT >= 30) {
            host.getWindow().setDecorFitsSystemWindows(false);
            final WindowInsetsController controller = host.getWindow().getInsetsController();
            if (controller != null) {
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                controller.hide(WindowInsets.Type.systemBars());
            }
        } else {
            host.getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN |
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY |
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    static void mark(String closedLabel) {
        Log.i(TAG, closedLabel + " t_ms=" + SystemClock.elapsedRealtime());
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        edge(this);
        final FrameLayout frame = new FrameLayout(this);
        surface = new GameSurface();
        frame.addView(surface, new FrameLayout.LayoutParams(-1, -1));
        final TextView anchor = new TextView(this);
        anchor.setText("\u4e3b\u9875");
        anchor.setTextSize(18);
        anchor.setTextColor(0xffeef5ff);
        final FrameLayout.LayoutParams label = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        label.bottomMargin = Math.round(28 * getResources().getDisplayMetrics().density);
        frame.addView(anchor, label);
        setContentView(frame);
    }

    private final class GameSurface extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF help = new RectF();
        private boolean ready;
        private boolean pressed;
        private boolean used;
        private final Runnable release = () -> {
            ready = true;
            invalidate();
            mark("READY");
        };

        GameSurface() {
            super(LoadingActivity.this);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            setFocusable(false);
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            mark("LOADING_96");
            postDelayed(release, READY_DELAY_MS);
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(release);
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.drawColor(0xff102339);
            final float w = getWidth(), h = getHeight(), x = w / 2f, y = h / 2f;
            final float s = Math.min(w, h) / 440f;
            paint.setColor(0xfff1f7ff);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
            if (!ready) {
                paint.setTextSize(38 * s);
                canvas.drawText("96%", x, y - 18 * s, paint);
                paint.setColor(0xff344861);
                canvas.drawRoundRect(x - 140*s, y + 20*s, x + 140*s, y + 35*s, 7*s, 7*s, paint);
                paint.setColor(0xff8ac9ff);
                canvas.drawRoundRect(x - 140*s, y + 20*s, x + (140 - 11.2f)*s, y + 35*s, 7*s, 7*s, paint);
                return;
            }
            help.set(x - 104*s, y - 43*s, x + 104*s, y + 43*s);
            paint.setColor(pressed ? 0xff20598f : 0xff346ca3);
            canvas.drawRoundRect(help, 15*s, 15*s, paint);
            paint.setColor(Color.WHITE);
            paint.setTextSize(41*s);
            final Paint.FontMetrics fm = paint.getFontMetrics();
            canvas.drawText("Help", x, y - (fm.ascent + fm.descent)/2, paint);
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (!ready || used) return false;
            final boolean inside = help.contains(event.getX(), event.getY()) && event.getPointerCount() == 1;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    pressed = inside;
                    invalidate();
                    return pressed;
                case MotionEvent.ACTION_MOVE:
                case MotionEvent.ACTION_POINTER_DOWN:
                    pressed &= inside;
                    invalidate();
                    return true;
                case MotionEvent.ACTION_UP:
                    final boolean hit = pressed && inside && (event.getFlags() & MotionEvent.FLAG_CANCELED) == 0;
                    pressed = false;
                    invalidate();
                    if (hit) {
                        used = true;
                        mark("HELP_TOUCHED");
                        startActivity(new Intent(LoadingActivity.this, ResultActivity.class));
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    pressed = false;
                    invalidate();
                    return true;
                default:
                    return false;
            }
        }
    }
}
