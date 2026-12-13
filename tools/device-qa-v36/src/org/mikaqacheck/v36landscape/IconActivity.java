package org.mikaqacheck.v36landscape;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

/** A right arrow with no text, accessibility node, or click action. */
public final class IconActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        final FrameLayout frame = new FrameLayout(this);
        frame.addView(new IconSurface(), new FrameLayout.LayoutParams(-1, -1));
        final TextView anchor = new TextView(this);
        anchor.setText("\u4e3b\u9875");
        anchor.setTextSize(18);
        anchor.setTextColor(0xff152236);
        final FrameLayout.LayoutParams label = new FrameLayout.LayoutParams(-2,-2,Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        label.topMargin = Math.round(96 * getResources().getDisplayMetrics().density);
        frame.addView(anchor,label);
        setContentView(frame);
        LoadingActivity.mark("ICON_READY");
    }

    private final class IconSurface extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF target = new RectF();
        private boolean pressed;
        private boolean launched;

        IconSurface() {
            super(IconActivity.this);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            setFocusable(false);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.drawColor(0xfff6f8fc);
            final float x = getWidth() * 0.57f;
            final float y = getHeight() * 0.58f;
            final float s = getResources().getDisplayMetrics().density;
            target.set(x-59*s,y-59*s,x+59*s,y+59*s);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(pressed ? 0xffdcf0ff : 0xfff6f8fc);
            canvas.drawRoundRect(target,18*s,18*s,paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(0xff25496b);
            paint.setStrokeWidth(4.5f*s);
            paint.setStrokeCap(Paint.Cap.ROUND);
            canvas.drawLine(x-29*s,y,x+27*s,y,paint);
            canvas.drawLine(x+27*s,y,x+11*s,y-16*s,paint);
            canvas.drawLine(x+27*s,y,x+11*s,y+16*s,paint);
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (launched) return false;
            final boolean inside = event.getPointerCount()==1 && target.contains(event.getX(),event.getY());
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    pressed=inside; invalidate(); return inside;
                case MotionEvent.ACTION_MOVE:
                case MotionEvent.ACTION_POINTER_DOWN:
                    pressed &= inside; invalidate(); return true;
                case MotionEvent.ACTION_UP:
                    final boolean hit=pressed && inside && (event.getFlags() & MotionEvent.FLAG_CANCELED)==0;
                    pressed=false; invalidate();
                    if (hit) {
                        launched=true;
                        LoadingActivity.mark("ICON_TOUCHED");
                        startActivity(new Intent(IconActivity.this, IconResultActivity.class));
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    pressed=false; invalidate(); return true;
                default:
                    return false;
            }
        }
    }
}
