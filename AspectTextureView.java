package app.procam;

import android.content.Context;
import android.view.TextureView;
import android.view.View;

/** TextureView, сохраняющий пропорции превью (портретная ориентация). */
public class AspectTextureView extends TextureView {
    private int ratioW = 3, ratioH = 4;

    public AspectTextureView(Context c) {
        super(c);
    }

    public void setAspect(int w, int h) {
        if (w <= 0 || h <= 0) return;
        ratioW = Math.min(w, h);
        ratioH = Math.max(w, h);
        requestLayout();
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        int w = View.MeasureSpec.getSize(wSpec);
        int h = View.MeasureSpec.getSize(hSpec);
        int newH = (int) ((long) w * ratioH / ratioW);
        if (h > 0 && newH > h) {
            newH = h;
            w = (int) ((long) h * ratioW / ratioH);
        }
        setMeasuredDimension(w, newH);
    }
}
