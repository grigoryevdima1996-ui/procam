package app.procam;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/** Круглая кнопка затвора: фото (белая) / видео (красная, при записи — квадрат). */
public class ShutterButton extends View {
    private boolean video = false;
    private boolean recording = false;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float d;

    public ShutterButton(Context c) {
        super(c);
        d = c.getResources().getDisplayMetrics().density;
    }

    public void setStyle(boolean video, boolean recording) {
        this.video = video;
        this.recording = recording;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        float cx = getWidth() / 2f, cy = getHeight() / 2f;
        float r = Math.min(getWidth(), getHeight()) / 2f - 3f * d;
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(4f * d);
        p.setColor(Color.WHITE);
        c.drawCircle(cx, cy, r, p);
        p.setStyle(Paint.Style.FILL);
        if (video) {
            p.setColor(Color.rgb(235, 40, 40));
            if (recording) {
                float s = r * 0.42f;
                c.drawRoundRect(new RectF(cx - s, cy - s, cx + s, cy + s), 6f * d, 6f * d, p);
            } else {
                c.drawCircle(cx, cy, r - 8f * d, p);
            }
        } else {
            p.setColor(Color.WHITE);
            c.drawCircle(cx, cy, r - 8f * d, p);
        }
    }
}
