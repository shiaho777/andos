package com.andos.desktop;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;

final class BootAnimation {
    static final float WIDTH = 100, TOP = -50, BOTTOM = 50, INTRO = 1.2f;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path mark = new Path();

    BootAnimation() {
        mark.moveTo(-48, 50);
        mark.lineTo(-12, -50);
        mark.lineTo(12, -50);
        mark.lineTo(48, 50);
        mark.lineTo(26, 50);
        mark.lineTo(19, 30);
        mark.lineTo(-19, 30);
        mark.lineTo(-26, 50);
        mark.close();
        mark.moveTo(-13, 12);
        mark.lineTo(13, 12);
        mark.lineTo(0, -25);
        mark.close();
    }

    void draw(Canvas canvas, float x, float y, float unit, float t) {
        int saved = canvas.save();
        canvas.translate(x, y);
        canvas.scale(unit, unit);
        paint.setColor(0xff82d8ff);
        paint.setAlpha(Math.round(255 * Math.min(1, Math.max(0, t / INTRO))));
        canvas.drawPath(mark, paint);
        canvas.restoreToCount(saved);
    }
}
