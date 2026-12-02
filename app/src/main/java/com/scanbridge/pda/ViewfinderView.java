package com.scanbridge.pda;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.content.Context;
import android.util.AttributeSet;
import android.view.View;

/** 静态取景框 + 遮罩。刻意不做动画：全屏 30fps 重绘会拖垮低端机。 */
public class ViewfinderView extends View {

    private final Paint dim = new Paint();
    private final Paint framePaint = new Paint();
    private final Paint corner = new Paint();

    public ViewfinderView(Context c) {
        super(c);
        init();
    }

    public ViewfinderView(Context c, AttributeSet a) {
        super(c, a);
        init();
    }

    public ViewfinderView(Context c, AttributeSet a, int defStyle) {
        super(c, a, defStyle);
        init();
    }

    private void init() {
        dim.setColor(0x66000000);
        framePaint.setColor(0xFF00E676);
        framePaint.setStyle(Paint.Style.STROKE);
        framePaint.setStrokeWidth(5f);
        framePaint.setAntiAlias(true);
        corner.setColor(0xFF00E676);
        corner.setStyle(Paint.Style.FILL);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w == 0 || h == 0) {
            return;
        }

        // 常见一维条码多为横向，取景框做成扁的更容易对准
        int fw = (int) (w * 0.86f);
        int fh = (int) frameHeight(h, w);
        int left = (w - fw) / 2;
        int top = (h - fh) / 2;
        Rect frame = new Rect(left, top, left + fw, top + fh);

        canvas.drawRect(0, 0, w, frame.top, dim);
        canvas.drawRect(0, frame.bottom, w, h, dim);
        canvas.drawRect(0, frame.top, frame.left, frame.bottom, dim);
        canvas.drawRect(frame.right, frame.top, w, frame.bottom, dim);

        canvas.drawRect(frame, framePaint);

        // 四角加粗，方便对准
        int c = 22;
        canvas.drawRect(frame.left, frame.top, frame.left + c, frame.top + 6, corner);
        canvas.drawRect(frame.left, frame.top, frame.left + 6, frame.top + c, corner);
        canvas.drawRect(frame.right - c, frame.top, frame.right, frame.top + 6, corner);
        canvas.drawRect(frame.right - 6, frame.top, frame.right, frame.top + c, corner);
        canvas.drawRect(frame.left, frame.bottom - 6, frame.left + c, frame.bottom, corner);
        canvas.drawRect(frame.left, frame.bottom - c, frame.left + 6, frame.bottom, corner);
        canvas.drawRect(frame.right - c, frame.bottom - 6, frame.right, frame.bottom, corner);
        canvas.drawRect(frame.right - 6, frame.bottom - c, frame.right, frame.bottom, corner);
    }

    private float frameHeight(int h, int w) {
        float v = Math.min(w, h) * 0.45f;
        if (v < 140f) {
            v = 140f;
        }
        return v;
    }
}
