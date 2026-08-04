package com.example.lumostrack;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PointF;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class SunOverlayView extends View {
    private final Paint pathPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint highlightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sunPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sunCorePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sunRayPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint centerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float[] rotation = new float[9];

    private double latitude = 31.2304;
    private double longitude = 121.4737;
    private double declinationDeg = 0.0;
    private long selectedTime = System.currentTimeMillis();
    private float horizontalFovDeg = 62f;
    private float verticalFovDeg = 48f;
    // World-space correction for fixed compass and optical boresight error.
    private final float[] correctionQuaternion = new float[]{0f, 0f, 0f, 1f};
    private boolean hasOrientation;

    public SunOverlayView(Context context) {
        this(context, null);
    }

    public SunOverlayView(Context context, AttributeSet attrs) {
        super(context, attrs);
        pathPaint.setColor(Color.rgb(255, 190, 68));
        pathPaint.setStyle(Paint.Style.STROKE);
        pathPaint.setStrokeWidth(dp(3.2f));
        pathPaint.setStrokeCap(Paint.Cap.ROUND);
        pathPaint.setStrokeJoin(Paint.Join.ROUND);
        shadowPaint.setColor(Color.argb(105, 255, 143, 32));
        shadowPaint.setStyle(Paint.Style.STROKE);
        shadowPaint.setStrokeWidth(dp(11));
        shadowPaint.setStrokeCap(Paint.Cap.ROUND);
        shadowPaint.setShadowLayer(dp(9), 0, 0, Color.argb(150, 255, 139, 26));
        highlightPaint.setColor(Color.argb(205, 255, 245, 215));
        highlightPaint.setStyle(Paint.Style.STROKE);
        highlightPaint.setStrokeWidth(dp(0.9f));
        highlightPaint.setStrokeCap(Paint.Cap.ROUND);
        sunPaint.setStyle(Paint.Style.FILL);
        sunCorePaint.setColor(Color.rgb(255, 252, 235));
        sunCorePaint.setStyle(Paint.Style.FILL);
        sunRayPaint.setColor(Color.argb(230, 255, 207, 104));
        sunRayPaint.setStyle(Paint.Style.STROKE);
        sunRayPaint.setStrokeWidth(dp(1.5f));
        sunRayPaint.setStrokeCap(Paint.Cap.ROUND);
        setLayerType(LAYER_TYPE_SOFTWARE, null);
        textPaint.setColor(Color.WHITE);
        textPaint.setTextSize(dp(12));
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setShadowLayer(dp(3), 0, dp(1), Color.BLACK);
        labelPaint.setColor(Color.argb(205, 17, 21, 24));
        labelPaint.setStyle(Paint.Style.FILL);
        tickPaint.setColor(Color.argb(220, 255, 245, 220));
        tickPaint.setStyle(Paint.Style.FILL);
        centerPaint.setColor(Color.argb(190, 255, 255, 255));
        centerPaint.setStyle(Paint.Style.STROKE);
        centerPaint.setStrokeWidth(dp(1));
        centerPaint.setPathEffect(new DashPathEffect(new float[]{dp(4), dp(5)}, 0));
    }

    public void setOrientation(float[] matrix) {
        System.arraycopy(matrix, 0, rotation, 0, 9);
        hasOrientation = true;
        invalidate();
    }

    public float[] getOrientationMatrix() {
        return hasOrientation ? rotation.clone() : null;
    }

    public void setLocation(double latitude, double longitude, double declinationDeg) {
        this.latitude = latitude;
        this.longitude = longitude;
        this.declinationDeg = declinationDeg;
        invalidate();
    }

    public void setSelectedTime(long selectedTime) {
        this.selectedTime = selectedTime;
        invalidate();
    }

    public void setFieldOfView(float horizontal, float vertical) {
        if (horizontal > 20 && horizontal < 140) horizontalFovDeg = horizontal;
        if (vertical > 15 && vertical < 120) verticalFovDeg = vertical;
        invalidate();
    }

    public void setCorrectionQuaternion(float[] quaternion) {
        if (quaternion == null || quaternion.length < 4) return;
        System.arraycopy(quaternion, 0, correctionQuaternion, 0, 4);
        normalizeQuaternion(correctionQuaternion);
        invalidate();
    }

    public float[] getCorrectionQuaternion() {
        return correctionQuaternion.clone();
    }

    public boolean hasCorrection() {
        return Math.abs(correctionQuaternion[0]) > 0.0001f
                || Math.abs(correctionQuaternion[1]) > 0.0001f
                || Math.abs(correctionQuaternion[2]) > 0.0001f;
    }

    /** Returns a world rotation that places the selected sun at the center crosshair. */
    public float[] calibrateSelectedSunToCenter() {
        if (!hasOrientation) return null;
        SunCalculator.Position selected = SunCalculator.position(selectedTime, latitude, longitude);
        if (selected.altitudeDeg < -2) return null;
        float[] cameraCenterWorld = new float[]{-rotation[2], -rotation[5], -rotation[8]};
        float[] correction = rotationBetween(cameraCenterWorld, worldVector(selected));
        System.arraycopy(correction, 0, correctionQuaternion, 0, 4);
        invalidate();
        return correction.clone();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (!hasOrientation) {
            drawCenteredMessage(canvas, "正在读取手机方向...");
            return;
        }

        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        canvas.drawCircle(cx, cy, dp(18), centerPaint);
        canvas.drawLine(cx - dp(28), cy, cx + dp(28), cy, centerPaint);
        canvas.drawLine(cx, cy - dp(28), cx, cy + dp(28), centerPaint);

        long dayStart = SunCalculator.localDayStart(selectedTime);
        Path path = new Path();
        boolean pathOpen = false;
        List<HourMark> marks = new ArrayList<>();

        for (int minute = 0; minute <= 1440; minute += 5) {
            long time = dayStart + minute * 60000L;
            SunCalculator.Position position = SunCalculator.position(time, latitude, longitude);
            if (position.altitudeDeg < -2) {
                pathOpen = false;
                continue;
            }
            PointF point = project(position);
            if (point == null || point.x < -getWidth() || point.x > getWidth() * 2f
                    || point.y < -getHeight() || point.y > getHeight() * 2f) {
                pathOpen = false;
                continue;
            }
            if (!pathOpen) path.moveTo(point.x, point.y);
            else path.lineTo(point.x, point.y);
            pathOpen = true;
            if (minute % 60 == 0 && isOnScreen(point, dp(24))) {
                marks.add(new HourMark(point, minute / 60));
            }
        }

        pathPaint.setShader(new LinearGradient(0, 0, getWidth(), getHeight(),
                Color.rgb(255, 220, 134), Color.rgb(255, 155, 45), Shader.TileMode.CLAMP));
        canvas.drawPath(path, shadowPaint);
        canvas.drawPath(path, pathPaint);
        canvas.drawPath(path, highlightPaint);
        pathPaint.setShader(null);
        for (HourMark mark : marks) {
            if (mark.hour % 2 == 0) drawHourMark(canvas, mark);
        }

        SunCalculator.Position selected = SunCalculator.position(selectedTime, latitude, longitude);
        PointF sun = project(selected);
        if (sun != null && isOnScreen(sun, dp(30))) {
            drawSun(canvas, sun);
        } else {
            drawDirectionHint(canvas, selected);
        }
    }

    private void drawHourMark(Canvas canvas, HourMark mark) {
        String label = String.format(Locale.CHINA, "%02d", mark.hour);
        float y = mark.point.y - dp(12);
        textPaint.setTextSize(dp(10));
        float halfWidth = textPaint.measureText(label) / 2f + dp(5);
        RectF background = new RectF(mark.point.x - halfWidth, y - dp(10),
                mark.point.x + halfWidth, y + dp(3));
        canvas.drawRoundRect(background, dp(5), dp(5), labelPaint);
        canvas.drawCircle(mark.point.x, mark.point.y, dp(3.2f), labelPaint);
        canvas.drawCircle(mark.point.x, mark.point.y, dp(1.7f), tickPaint);
        canvas.drawText(label, mark.point.x, y, textPaint);
        textPaint.setTextSize(dp(12));
    }

    private void drawSun(Canvas canvas, PointF sun) {
        float glowRadius = dp(31);
        sunPaint.setShader(new RadialGradient(sun.x, sun.y, glowRadius,
                new int[]{Color.argb(235, 255, 252, 225), Color.argb(220, 255, 191, 65),
                        Color.argb(70, 255, 139, 26), Color.TRANSPARENT},
                new float[]{0f, 0.30f, 0.66f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawCircle(sun.x, sun.y, glowRadius, sunPaint);
        sunPaint.setShader(null);

        for (int i = 0; i < 8; i++) {
            double angle = Math.toRadians(i * 45.0);
            float inner = dp(18);
            float outer = dp(i % 2 == 0 ? 25 : 23);
            canvas.drawLine(sun.x + (float) Math.cos(angle) * inner,
                    sun.y + (float) Math.sin(angle) * inner,
                    sun.x + (float) Math.cos(angle) * outer,
                    sun.y + (float) Math.sin(angle) * outer, sunRayPaint);
        }
        canvas.drawCircle(sun.x, sun.y, dp(8.5f), sunCorePaint);

        String label = new SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(new Date(selectedTime));
        textPaint.setTextSize(dp(12));
        float labelY = sun.y + dp(43);
        float halfWidth = textPaint.measureText(label) / 2f + dp(9);
        RectF background = new RectF(sun.x - halfWidth, labelY - dp(15),
                sun.x + halfWidth, labelY + dp(5));
        canvas.drawRoundRect(background, dp(7), dp(7), labelPaint);
        canvas.drawText(label, sun.x, labelY, textPaint);
    }

    private PointF project(SunCalculator.Position position) {
        float[] world = worldVector(position);
        if (hasCorrection()) world = rotateByInverseQuaternion(world, correctionQuaternion);
        float east = world[0];
        float north = world[1];
        float up = world[2];

        float deviceX = rotation[0] * east + rotation[3] * north + rotation[6] * up;
        float deviceY = rotation[1] * east + rotation[4] * north + rotation[7] * up;
        float deviceZ = rotation[2] * east + rotation[5] * north + rotation[8] * up;
        float depth = -deviceZ;
        if (depth <= 0.02f) return null;

        float fx = (float) (getWidth() / (2.0 * Math.tan(Math.toRadians(horizontalFovDeg / 2.0))));
        float fy = (float) (getHeight() / (2.0 * Math.tan(Math.toRadians(verticalFovDeg / 2.0))));
        return new PointF(getWidth() / 2f + fx * deviceX / depth,
                getHeight() / 2f - fy * deviceY / depth);
    }

    private float[] worldVector(SunCalculator.Position position) {
        double magneticAzimuth = Math.toRadians(position.azimuthDeg - declinationDeg);
        double altitude = Math.toRadians(position.altitudeDeg);
        return new float[]{
                (float) (Math.cos(altitude) * Math.sin(magneticAzimuth)),
                (float) (Math.cos(altitude) * Math.cos(magneticAzimuth)),
                (float) Math.sin(altitude)
        };
    }

    private static float[] rotationBetween(float[] from, float[] to) {
        normalizeVector(from);
        normalizeVector(to);
        float dot = Math.max(-1f, Math.min(1f,
                from[0] * to[0] + from[1] * to[1] + from[2] * to[2]));
        float[] cross = new float[]{from[1] * to[2] - from[2] * to[1],
                from[2] * to[0] - from[0] * to[2], from[0] * to[1] - from[1] * to[0]};
        if (dot < -0.9999f) {
            float[] axis = Math.abs(from[0]) < 0.8f
                    ? new float[]{0f, -from[2], from[1]}
                    : new float[]{-from[2], 0f, from[0]};
            normalizeVector(axis);
            return new float[]{axis[0], axis[1], axis[2], 0f};
        }
        float scale = (float) Math.sqrt((1f + dot) * 2f);
        if (scale < 0.0001f) return new float[]{0f, 0f, 0f, 1f};
        float inverseScale = 1f / scale;
        float[] q = new float[]{cross[0] * inverseScale, cross[1] * inverseScale,
                cross[2] * inverseScale, scale * 0.5f};
        normalizeQuaternion(q);
        return q;
    }

    private static float[] rotateByInverseQuaternion(float[] vector, float[] q) {
        float[] inverse = new float[]{-q[0], -q[1], -q[2], q[3]};
        float[] first = quaternionMultiply(inverse, new float[]{vector[0], vector[1], vector[2], 0f});
        float[] result = quaternionMultiply(first, q);
        return new float[]{result[0], result[1], result[2]};
    }

    private static float[] quaternionMultiply(float[] a, float[] b) {
        return new float[]{
                a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1],
                a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0],
                a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3],
                a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2]
        };
    }

    private static void normalizeQuaternion(float[] quaternion) {
        float norm = (float) Math.sqrt(quaternion[0] * quaternion[0]
                + quaternion[1] * quaternion[1] + quaternion[2] * quaternion[2]
                + quaternion[3] * quaternion[3]);
        if (norm < 0.0001f) {
            quaternion[0] = quaternion[1] = quaternion[2] = 0f;
            quaternion[3] = 1f;
            return;
        }
        for (int i = 0; i < 4; i++) quaternion[i] /= norm;
    }

    private static void normalizeVector(float[] vector) {
        float norm = (float) Math.sqrt(vector[0] * vector[0]
                + vector[1] * vector[1] + vector[2] * vector[2]);
        if (norm < 0.0001f) return;
        for (int i = 0; i < 3; i++) vector[i] /= norm;
    }

    private void drawDirectionHint(Canvas canvas, SunCalculator.Position position) {
        String text;
        if (position.altitudeDeg < 0) text = "太阳在地平线下";
        else text = String.format(Locale.CHINA, "转动手机寻找太阳  %.0f° / %.0f°",
                    position.azimuthDeg, position.altitudeDeg);
        textPaint.setTextSize(dp(14));
        canvas.drawText(text, getWidth() / 2f, getHeight() * 0.72f, textPaint);
        textPaint.setTextSize(dp(12));
    }

    private void drawCenteredMessage(Canvas canvas, String message) {
        textPaint.setTextSize(dp(15));
        canvas.drawText(message, getWidth() / 2f, getHeight() / 2f, textPaint);
        textPaint.setTextSize(dp(12));
    }

    private boolean isOnScreen(PointF point, float padding) {
        return point.x >= padding && point.x <= getWidth() - padding
                && point.y >= padding && point.y <= getHeight() - padding;
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    private static final class HourMark {
        final PointF point;
        final int hour;
        HourMark(PointF point, int hour) {
            this.point = point;
            this.hour = hour;
        }
    }
}
