package com.hakios.desktop;

import android.graphics.Canvas;
import android.graphics.Paint;

final class BootAnimation {
    static final float WIDTH = 100, TOP = -50, BOTTOM = 50, INTRO = 1.2f;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    void draw(Canvas canvas, float x, float y, float unit, float t) {
        int saved = canvas.save();
        canvas.translate(x, y);
        canvas.scale(unit, unit);
        paint.setColor(0xff82d8ff);
        paint.setAlpha(Math.round(255 * Math.min(1, Math.max(0, t / INTRO))));
        canvas.drawRoundRect(-44, -50, -24, 50, 6, 6, paint);
        canvas.drawRoundRect(24, -50, 44, 50, 6, 6, paint);
        canvas.drawRect(-24, -9, 24, 9, paint);
        canvas.restoreToCount(saved);
    }
}
