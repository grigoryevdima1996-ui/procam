package app.procam;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.View;

/** Сетка, уровень (горизонт) и кольцо фокусировки поверх превью. */
public class OverlayView extends View {
    public int gridMode = 0; // 0 нет, 1 по третям, 2 золотое сечение
    public boolean showLevel = false;
    private float roll = 0f;
    private float fx, fy;
    private boolean focusOn = false;
    private boolean focusLocked = false;
    private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint level = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float d;

    public OverlayView(Context c) {
        super(c);
        d = c.getResources().getDisplayMetrics().density;
        grid.setColor(Color.argb(110, 255, 255, 255));
        grid.setStrokeWidth(1f * d);
        level.setStrokeWidth(2f * d);
        level.setStyle(Paint.Style.STROKE);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(2f * d);
    }

    public void setRoll(float deg) {
        // ближайшая ось: -45..45
        float r = ((deg + 45f) % 90f + 90f) % 90f - 45f;
        if (Math.abs(r - roll) > 0.2f) {
            roll = r;
            if (showLevel) invalidate();
        }
    }

    public void showFocus(float x, float y, boolean locked) {
        fx = x;
        fy = y;
        focusOn = true;
        focusLocked = locked;
        invalidate();
    }

    public void hideFocus() {
        focusOn = false;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        if (gridMode == 1) {
            for (int i = 1; i <= 2; i++) {
                c.drawLine(w * i / 3f, 0, w * i / 3f, h, grid);
                c.drawLine(0, h * i / 3f, w, h * i / 3f, grid);
            }
        } else if (gridMode == 2) {
            float a = 0.382f, b = 0.618f;
            c.drawLine(w * a, 0, w * a, h, grid);
            c.drawLine(w * b, 0, w * b, h, grid);
            c.drawLine(0, h * a, w, h * a, grid);
            c.drawLine(0, h * b, w, h * b, grid);
        }
        if (showLevel) {
            boolean ok = Math.abs(roll) < 1.0f;
            level.setColor(ok ? Color.rgb(80, 220, 100) : Color.rgb(255, 214, 10));
            float cx = w / 2f, cy = h / 2f, half = 60f * d;
            c.drawLine(cx - 100f * d, cy, cx - 70f * d, cy, level);
            c.drawLine(cx + 70f * d, cy, cx + 100f * d, cy, level);
            c.save();
            c.rotate(-roll, cx, cy);
            c.drawLine(cx - half, cy, cx + half, cy, level);
            c.restore();
        }
        if (focusOn) {
            ring.setColor(focusLocked ? Color.rgb(255, 214, 10) : Color.WHITE);
            c.drawCircle(fx, fy, 38f * d, ring);
            c.drawCircle(fx, fy, 3f * d, ring);
        }
    }
}
