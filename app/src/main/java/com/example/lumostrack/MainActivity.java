package com.example.lumostrack;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.hardware.GeomagneticField;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.location.Criteria;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity implements SensorEventListener, LocationListener {
    private static final int REQUEST_PERMISSIONS = 10;
    // Camera2 preview frames arrive later than sensor events. Delay the pose to match the image.
    private static final long CAMERA_PIPELINE_DELAY_NS = 110_000_000L;

    private TextureView cameraView;
    private SunOverlayView overlayView;
    private TextView statusView;
    private TextView dateView;
    private TextView dateOffsetView;
    private TextView timeView;
    private TextView calibrationStatusView;
    private Button calibrationButton;
    private SeekBar dateSeek;
    private SeekBar timeSeek;
    private static final int DATE_SLIDER_RANGE_DAYS = 365;

    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private long latestCameraFrameTimestampNs;

    private SensorManager sensorManager;
    private Sensor rotationSensor;
    private Sensor gameRotationSensor;
    private Sensor gyroscopeSensor;
    private Sensor magneticFieldSensor;
    private final ArrayDeque<OrientationSample> orientationSamples = new ArrayDeque<>();
    private float[] latestAbsoluteRotation;
    private float[] latestGameRotation;
    private float[] calibrationBaseRotation;
    private float[] gameBaseRotation;
    private boolean gyroAnchoredTracking;
    private boolean directionLockNeedsRefresh = true;
    private long stableSinceNs;
    private static final long STABLE_LOCK_DURATION_NS = 1_000_000_000L;
    private static final float STABLE_GYRO_THRESHOLD_RAD_S = 0.06f;
    private float expectedFieldStrengthUt = 50f;
    private float expectedInclinationDeg = 45f;
    private float smoothedFieldStrengthUt;
    private float smoothedFieldDeviationUt;
    private float magneticQuality;
    private float lockedMagneticQuality;
    private boolean hasMagneticReading;
    private int magneticAccuracy = SensorManager.SENSOR_STATUS_UNRELIABLE;
    private int lastMagneticConfidenceLevel = -1;
    private LocationManager locationManager;
    private boolean usingFallbackLocation = true;
    private double latitude = 31.2304;
    private double longitude = 121.4737;
    private float altitudeMeters;
    private float declinationDegrees;
    private boolean calibrationMode;

    private int dateOffsetDays;
    private int minuteOfDay;
    private boolean liveMode = true;
    private final Handler clockHandler = new Handler(Looper.getMainLooper());
    private final Runnable clockTicker = new Runnable() {
        @Override public void run() {
            if (liveMode) {
                syncToNow();
                clockHandler.postDelayed(this, 1000L);
            }
        }
    };
    private final Runnable orientationTicker = new Runnable() {
        @Override public void run() {
            long targetTimestamp = System.nanoTime() - CAMERA_PIPELINE_DELAY_NS;
            OrientationSample newest = orientationSamples.peekLast();
            if (newest != null && latestCameraFrameTimestampNs > 0
                    && Math.abs(newest.timestampNs - latestCameraFrameTimestampNs) < 500_000_000L) {
                targetTimestamp = latestCameraFrameTimestampNs;
            }
            OrientationSample selected = null;
            for (OrientationSample sample : orientationSamples) {
                if (sample.timestampNs <= targetTimestamp) selected = sample;
                else break;
            }
            if (selected != null) {
                while (orientationSamples.peekFirst() != null
                        && orientationSamples.peekFirst() != selected) {
                    orientationSamples.removeFirst();
                }
                overlayView.setOrientation(selected.matrix);
            }
            clockHandler.postDelayed(this, 16L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.rgb(21, 25, 29));
        getWindow().setNavigationBarColor(Color.rgb(21, 25, 29));

        sensorManager = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        gameRotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
        gyroscopeSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        magneticFieldSensor = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD);
        locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        updateExpectedGeomagneticField();

        Calendar now = Calendar.getInstance();
        minuteOfDay = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE);
        buildInterface();
        SharedPreferences calibration = getSharedPreferences("solar_calibration", MODE_PRIVATE);
        if (calibration.getBoolean("quaternion", false)) {
            float[] savedCorrection = new float[]{calibration.getFloat("qx", 0f),
                    calibration.getFloat("qy", 0f), calibration.getFloat("qz", 0f),
                    calibration.getFloat("qw", 1f)};
            overlayView.setCorrectionQuaternion(savedCorrection);
            calibrationStatusView.setText("校准：已保存");
        }
        syncToNow();
        updateStatus();
        requestRequiredPermissions();
    }

    private void buildInterface() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        cameraView = new TextureView(this);
        cameraView.setSurfaceTextureListener(textureListener);
        root.addView(cameraView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        overlayView = new SunOverlayView(this);
        root.addView(overlayView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        statusView = new TextView(this);
        statusView.setTextColor(Color.WHITE);
        statusView.setTextSize(13);
        statusView.setGravity(Gravity.START);
        statusView.setPadding(dp(14), dp(10), dp(14), dp(10));
        statusView.setBackgroundColor(Color.argb(185, 18, 22, 26));
        FrameLayout.LayoutParams statusParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        statusParams.gravity = Gravity.TOP;
        statusParams.setMargins(dp(12), dp(12), dp(12), 0);
        root.addView(statusView, statusParams);

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(dp(12), dp(9), dp(12), dp(9));
        controls.setBackgroundColor(Color.argb(220, 18, 22, 26));

        LinearLayout dateRow = new LinearLayout(this);
        dateRow.setOrientation(LinearLayout.HORIZONTAL);
        dateRow.setGravity(Gravity.CENTER_VERTICAL);
        Button previous = makeButton("<");
        previous.setContentDescription("前一天");
        Button today = makeButton("现在");
        Button next = makeButton(">");
        next.setContentDescription("后一天");
        dateView = makeLabel(15, Gravity.CENTER);
        dateRow.addView(previous, new LinearLayout.LayoutParams(dp(48), dp(42)));
        dateRow.addView(dateView, new LinearLayout.LayoutParams(0, dp(42), 1));
        dateRow.addView(today, new LinearLayout.LayoutParams(dp(64), dp(42)));
        dateRow.addView(next, new LinearLayout.LayoutParams(dp(48), dp(42)));
        controls.addView(dateRow);

        LinearLayout dateSeekRow = new LinearLayout(this);
        dateSeekRow.setOrientation(LinearLayout.HORIZONTAL);
        dateSeekRow.setGravity(Gravity.CENTER_VERTICAL);
        dateSeek = new SeekBar(this);
        dateSeek.setMax(DATE_SLIDER_RANGE_DAYS * 2);
        dateSeek.setProgress(DATE_SLIDER_RANGE_DAYS);
        dateSeek.setContentDescription("日期滑块");
        dateOffsetView = makeLabel(14, Gravity.END | Gravity.CENTER_VERTICAL);
        dateOffsetView.setText("今天");
        dateSeekRow.addView(dateSeek, new LinearLayout.LayoutParams(0, dp(44), 1));
        dateSeekRow.addView(dateOffsetView, new LinearLayout.LayoutParams(dp(88), dp(44)));
        controls.addView(dateSeekRow);

        LinearLayout calibrationRow = new LinearLayout(this);
        calibrationRow.setOrientation(LinearLayout.HORIZONTAL);
        calibrationRow.setGravity(Gravity.CENTER_VERTICAL);
        calibrationStatusView = makeLabel(12, Gravity.START | Gravity.CENTER_VERTICAL);
        calibrationStatusView.setText("校准：未设置");
        calibrationButton = makeButton("太阳校准");
        Button resetCalibration = makeButton("重置");
        calibrationRow.addView(calibrationStatusView, new LinearLayout.LayoutParams(0, dp(36), 1));
        calibrationRow.addView(calibrationButton, new LinearLayout.LayoutParams(dp(94), dp(36)));
        calibrationRow.addView(resetCalibration, new LinearLayout.LayoutParams(dp(62), dp(36)));
        controls.addView(calibrationRow);

        LinearLayout timeRow = new LinearLayout(this);
        timeRow.setOrientation(LinearLayout.HORIZONTAL);
        timeRow.setGravity(Gravity.CENTER_VERTICAL);
        timeSeek = new SeekBar(this);
        timeSeek.setMax(1439);
        timeSeek.setProgress(minuteOfDay);
        timeView = makeLabel(16, Gravity.END | Gravity.CENTER_VERTICAL);
        timeRow.addView(timeSeek, new LinearLayout.LayoutParams(0, dp(44), 1));
        timeRow.addView(timeView, new LinearLayout.LayoutParams(dp(88), dp(44)));
        controls.addView(timeRow);

        FrameLayout.LayoutParams controlsParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        controlsParams.gravity = Gravity.BOTTOM;
        controlsParams.setMargins(dp(12), 0, dp(12), dp(12));
        root.addView(controls, controlsParams);
        setContentView(root);

        previous.setOnClickListener(v -> offsetDateBy(-1));
        next.setOnClickListener(v -> offsetDateBy(1));
        today.setOnClickListener(v -> {
            liveMode = true;
            clockHandler.removeCallbacks(clockTicker);
            syncToNow();
            clockHandler.postDelayed(clockTicker, 1000L);
        });
        dateSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) return;
                int offset = progress - DATE_SLIDER_RANGE_DAYS;
                if (dateOffsetDays == offset) return;
                dateOffsetDays = offset;
                liveMode = false;
                clockHandler.removeCallbacks(clockTicker);
                updateSelectedTime();
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        timeSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                minuteOfDay = progress;
                if (fromUser) {
                    liveMode = false;
                    clockHandler.removeCallbacks(clockTicker);
                    updateSelectedTime();
                }
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        calibrationButton.setOnClickListener(v -> {
            if (!calibrationMode) {
                calibrationMode = true;
                calibrationButton.setText("确认校准");
                updateStatus();
                return;
            }
            float[] correction = overlayView.calibrateSelectedSunToCenter();
            if (correction == null) {
                Toast.makeText(this, "太阳需在地平线上方，且方向传感器已就绪", Toast.LENGTH_SHORT).show();
                return;
            }
            getSharedPreferences("solar_calibration", MODE_PRIVATE).edit()
                    .clear().putBoolean("quaternion", true)
                    .putFloat("qx", correction[0]).putFloat("qy", correction[1])
                    .putFloat("qz", correction[2]).putFloat("qw", correction[3]).apply();
            stableSinceNs = 0L;
            if (latestGameRotation != null) {
                calibrationBaseRotation = overlayView.getOrientationMatrix();
                gameBaseRotation = latestGameRotation.clone();
                gyroAnchoredTracking = calibrationBaseRotation != null;
                directionLockNeedsRefresh = false;
                orientationSamples.clear();
            }
            calibrationMode = false;
            calibrationButton.setText("太阳校准");
            calibrationStatusView.setText(gyroAnchoredTracking ? "校准：已锁定陀螺仪" : "校准：已保存");
            updateStatus();
        });
        resetCalibration.setOnClickListener(v -> {
            overlayView.setCorrectionQuaternion(new float[]{0f, 0f, 0f, 1f});
            getSharedPreferences("solar_calibration", MODE_PRIVATE).edit().clear().apply();
            gyroAnchoredTracking = false;
            directionLockNeedsRefresh = true;
            lockedMagneticQuality = 0f;
            stableSinceNs = 0L;
            calibrationBaseRotation = null;
            gameBaseRotation = null;
            orientationSamples.clear();
            if (latestAbsoluteRotation != null) overlayView.setOrientation(latestAbsoluteRotation);
            calibrationMode = false;
            calibrationButton.setText("太阳校准");
            calibrationStatusView.setText("校准：未设置");
            updateStatus();
        });
    }

    private TextView makeLabel(float size, int gravity) {
        TextView label = new TextView(this);
        label.setTextColor(Color.WHITE);
        label.setTextSize(size);
        label.setGravity(gravity);
        return label;
    }

    private Button makeButton(String text) {
        Button button = new Button(this);
        button.setText(text);
        button.setTextColor(Color.WHITE);
        button.setTextSize(14);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setPadding(dp(4), 0, dp(4), 0);
        button.setBackgroundColor(Color.TRANSPARENT);
        return button;
    }

    private void offsetDateBy(int delta) {
        int offset = Math.max(-DATE_SLIDER_RANGE_DAYS,
                Math.min(DATE_SLIDER_RANGE_DAYS, dateOffsetDays + delta));
        if (offset == dateOffsetDays) return;
        dateOffsetDays = offset;
        liveMode = false;
        clockHandler.removeCallbacks(clockTicker);
        updateSelectedTime();
    }

    private void syncDateSeek() {
        if (dateSeek == null) return;
        int target = dateOffsetDays + DATE_SLIDER_RANGE_DAYS;
        if (dateSeek.getProgress() != target) dateSeek.setProgress(target);
    }

    private String dateOffsetLabel(int offset) {
        if (offset == 0) return "今天";
        if (offset == 1) return "明天";
        if (offset == -1) return "昨天";
        if (offset == 2) return "后天";
        if (offset == -2) return "前天";
        return offset > 0 ? offset + "天后" : (-offset) + "天前";
    }

    private void updateSelectedTime() {
        Calendar calendar = Calendar.getInstance();
        calendar.add(Calendar.DAY_OF_YEAR, dateOffsetDays);
        calendar.set(Calendar.HOUR_OF_DAY, minuteOfDay / 60);
        calendar.set(Calendar.MINUTE, minuteOfDay % 60);
        calendar.set(Calendar.SECOND, 0);
        calendar.set(Calendar.MILLISECOND, 0);
        long selected = calendar.getTimeInMillis();
        overlayView.setSelectedTime(selected);
        dateView.setText(new SimpleDateFormat("M月d日  EEE", Locale.CHINA).format(new Date(selected)));
        dateOffsetView.setText(dateOffsetLabel(dateOffsetDays));
        syncDateSeek();
        timeView.setText(String.format(Locale.CHINA, "%02d:%02d\n规划",
                minuteOfDay / 60, minuteOfDay % 60));
    }

    private void syncToNow() {
        Calendar now = Calendar.getInstance();
        dateOffsetDays = 0;
        minuteOfDay = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE);
        if (timeSeek != null && timeSeek.getProgress() != minuteOfDay) {
            timeSeek.setProgress(minuteOfDay);
        }
        syncDateSeek();
        if (dateOffsetView != null) dateOffsetView.setText(dateOffsetLabel(0));
        long currentTime = now.getTimeInMillis();
        overlayView.setSelectedTime(currentTime);
        dateView.setText(new SimpleDateFormat("M月d日  EEE", Locale.CHINA).format(new Date(currentTime)));
        timeView.setText(new SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(new Date(currentTime)) + "\n实时");
    }

    private void requestRequiredPermissions() {
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            boolean cameraMissing = checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED;
            boolean locationMissing = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED;
            if (cameraMissing || locationMissing) {
                requestPermissions(new String[]{Manifest.permission.CAMERA,
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION}, REQUEST_PERMISSIONS);
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_PERMISSIONS) {
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                    && cameraView.isAvailable()) openCamera(cameraView.getSurfaceTexture());
            startLocationUpdates();
            updateStatus();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        liveMode = true;
        clockHandler.removeCallbacks(clockTicker);
        clockHandler.removeCallbacks(orientationTicker);
        orientationSamples.clear();
        latestAbsoluteRotation = null;
        latestGameRotation = null;
        calibrationBaseRotation = null;
        gameBaseRotation = null;
        gyroAnchoredTracking = false;
        directionLockNeedsRefresh = true;
        lockedMagneticQuality = 0f;
        hasMagneticReading = false;
        smoothedFieldStrengthUt = 0f;
        smoothedFieldDeviationUt = 0f;
        magneticQuality = 0f;
        lastMagneticConfidenceLevel = -1;
        stableSinceNs = 0L;
        latestCameraFrameTimestampNs = 0L;
        syncToNow();
        clockHandler.postDelayed(clockTicker, 1000L);
        clockHandler.post(orientationTicker);
        startCameraThread();
        if (rotationSensor != null) {
            sensorManager.registerListener(this, rotationSensor, SensorManager.SENSOR_DELAY_FASTEST);
        }
        if (gameRotationSensor != null) {
            sensorManager.registerListener(this, gameRotationSensor, SensorManager.SENSOR_DELAY_FASTEST);
        }
        if (gyroscopeSensor != null) {
            sensorManager.registerListener(this, gyroscopeSensor, SensorManager.SENSOR_DELAY_GAME);
        }
        if (magneticFieldSensor != null) {
            sensorManager.registerListener(this, magneticFieldSensor, SensorManager.SENSOR_DELAY_GAME);
        }
        if (cameraView.isAvailable()) openCamera(cameraView.getSurfaceTexture());
        startLocationUpdates();
        updateStatus();
    }

    @Override
    protected void onPause() {
        clockHandler.removeCallbacks(clockTicker);
        clockHandler.removeCallbacks(orientationTicker);
        orientationSamples.clear();
        gyroAnchoredTracking = false;
        directionLockNeedsRefresh = true;
        lockedMagneticQuality = 0f;
        stableSinceNs = 0L;
        calibrationBaseRotation = null;
        gameBaseRotation = null;
        closeCamera();
        stopCameraThread();
        sensorManager.unregisterListener(this);
        try {
            locationManager.removeUpdates(this);
        } catch (SecurityException ignored) {}
        super.onPause();
    }

    private void startCameraThread() {
        if (cameraThread != null) return;
        cameraThread = new HandlerThread("CameraPreview");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
    }

    private void stopCameraThread() {
        if (cameraThread == null) return;
        cameraThread.quitSafely();
        try {
            cameraThread.join();
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        cameraThread = null;
        cameraHandler = null;
    }

    private final TextureView.SurfaceTextureListener textureListener = new TextureView.SurfaceTextureListener() {
        @Override public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
            openCamera(surface);
        }
        @Override public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {}
        @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) { return true; }
        @Override public void onSurfaceTextureUpdated(SurfaceTexture surface) {
            latestCameraFrameTimestampNs = surface.getTimestamp();
        }
    };

    private void openCamera(SurfaceTexture texture) {
        if (cameraDevice != null || texture == null || cameraHandler == null) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        CameraManager manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        try {
            String selectedId = null;
            CameraCharacteristics selected = null;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics characteristics = manager.getCameraCharacteristics(id);
                Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    selectedId = id;
                    selected = characteristics;
                    break;
                }
            }
            if (selectedId == null || selected == null) return;
            configureCameraGeometry(texture, selected);
            manager.openCamera(selectedId, cameraCallback, cameraHandler);
        } catch (CameraAccessException | SecurityException e) {
            statusView.setText("无法打开相机：" + e.getMessage());
        }
    }

    private void configureCameraGeometry(SurfaceTexture texture, CameraCharacteristics characteristics) {
        StreamConfigurationMap map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        android.util.Size preview = new android.util.Size(1280, 720);
        if (map != null) {
            android.util.Size[] sizes = map.getOutputSizes(SurfaceTexture.class);
            if (sizes != null && sizes.length > 0) {
                preview = Arrays.stream(sizes)
                        .filter(s -> s.getWidth() <= 1920 && s.getHeight() <= 1080)
                        .max((a, b) -> Long.compare((long) a.getWidth() * a.getHeight(),
                                (long) b.getWidth() * b.getHeight()))
                        .orElse(sizes[0]);
            }
        }
        texture.setDefaultBufferSize(preview.getWidth(), preview.getHeight());

        android.util.SizeF sensorSize = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        float[] focalLengths = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        if (sensorSize != null && focalLengths != null && focalLengths.length > 0) {
            float sensorFovX = (float) Math.toDegrees(
                    2 * Math.atan(sensorSize.getWidth() / (2 * focalLengths[0])));
            float sensorFovY = (float) Math.toDegrees(
                    2 * Math.atan(sensorSize.getHeight() / (2 * focalLengths[0])));
            overlayView.setFieldOfView(sensorFovY, sensorFovX);
        }
    }

    private final CameraDevice.StateCallback cameraCallback = new CameraDevice.StateCallback() {
        @Override public void onOpened(CameraDevice camera) {
            cameraDevice = camera;
            createPreviewSession();
        }
        @Override public void onDisconnected(CameraDevice camera) {
            camera.close();
            cameraDevice = null;
        }
        @Override public void onError(CameraDevice camera, int error) {
            camera.close();
            cameraDevice = null;
            runOnUiThread(() -> statusView.setText("相机发生错误：" + error));
        }
    };

    private void createPreviewSession() {
        if (cameraDevice == null || !cameraView.isAvailable()) return;
        SurfaceTexture texture = cameraView.getSurfaceTexture();
        if (texture == null) return;
        Surface surface = new Surface(texture);
        try {
            CaptureRequest.Builder request = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            request.addTarget(surface);
            request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            cameraDevice.createCaptureSession(Collections.singletonList(surface),
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession session) {
                            if (cameraDevice == null) return;
                            captureSession = session;
                            try {
                                session.setRepeatingRequest(request.build(), null, cameraHandler);
                            } catch (CameraAccessException ignored) {}
                        }
                        @Override public void onConfigureFailed(CameraCaptureSession session) {
                            runOnUiThread(() -> statusView.setText("相机预览配置失败"));
                        }
                    }, cameraHandler);
        } catch (CameraAccessException e) {
            statusView.setText("无法启动预览：" + e.getMessage());
        }
    }

    private void closeCamera() {
        if (captureSession != null) {
            captureSession.close();
            captureSession = null;
        }
        if (cameraDevice != null) {
            cameraDevice.close();
            cameraDevice = null;
        }
    }

    private void startLocationUpdates() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        try {
            Criteria criteria = new Criteria();
            criteria.setAccuracy(Criteria.ACCURACY_FINE);
            String provider = locationManager.getBestProvider(criteria, true);
            if (provider == null) provider = LocationManager.NETWORK_PROVIDER;
            Location last = locationManager.getLastKnownLocation(provider);
            if (last != null) applyLocation(last);
            locationManager.requestLocationUpdates(provider, 1000L, 1f, this);
        } catch (SecurityException | IllegalArgumentException ignored) {}
    }

    private void applyLocation(Location location) {
        latitude = location.getLatitude();
        longitude = location.getLongitude();
        altitudeMeters = location.hasAltitude() ? (float) location.getAltitude() : 0f;
        updateExpectedGeomagneticField();
        usingFallbackLocation = false;
        overlayView.setLocation(latitude, longitude, declinationDegrees);
        updateStatus();
    }

    private void updateExpectedGeomagneticField() {
        GeomagneticField field = new GeomagneticField((float) latitude, (float) longitude,
                altitudeMeters, System.currentTimeMillis());
        declinationDegrees = field.getDeclination();
        expectedFieldStrengthUt = field.getFieldStrength() / 1000f;
        expectedInclinationDeg = field.getInclination();
    }

    @Override public void onLocationChanged(Location location) { applyLocation(location); }
    @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
    @Override public void onProviderEnabled(String provider) {}
    @Override public void onProviderDisabled(String provider) { updateStatus(); }

    @Override
    public void onSensorChanged(SensorEvent event) {
        float[] matrix = new float[9];
        if (event.sensor.getType() == Sensor.TYPE_ROTATION_VECTOR) {
            SensorManager.getRotationMatrixFromVector(matrix, event.values);
            latestAbsoluteRotation = matrix;
            if (!gyroAnchoredTracking) enqueueOrientation(event.timestamp, matrix);
        } else if (event.sensor.getType() == Sensor.TYPE_GAME_ROTATION_VECTOR) {
            SensorManager.getRotationMatrixFromVector(matrix, event.values);
            latestGameRotation = matrix;
            if (gyroAnchoredTracking && calibrationBaseRotation != null && gameBaseRotation != null) {
                float[] relative = multiply3x3(transpose3x3(gameBaseRotation), matrix);
                enqueueOrientation(event.timestamp, multiply3x3(calibrationBaseRotation, relative));
            }
        } else if (event.sensor.getType() == Sensor.TYPE_GYROSCOPE) {
            float angularSpeed = (float) Math.sqrt(event.values[0] * event.values[0]
                    + event.values[1] * event.values[1] + event.values[2] * event.values[2]);
            if (angularSpeed <= STABLE_GYRO_THRESHOLD_RAD_S) {
                if (stableSinceNs == 0L) stableSinceNs = event.timestamp;
                if (directionLockNeedsRefresh
                        && event.timestamp - stableSinceNs >= STABLE_LOCK_DURATION_NS) {
                    refreshDirectionLock();
                }
            } else {
                stableSinceNs = 0L;
                if (!overlayView.hasCorrection() && !directionLockNeedsRefresh) {
                    directionLockNeedsRefresh = true;
                    updateStatus();
                }
            }
        } else if (event.sensor.getType() == Sensor.TYPE_MAGNETIC_FIELD) {
            updateMagneticQuality(event.values);
        }
    }

    private void updateMagneticQuality(float[] magnetic) {
        float strength = (float) Math.sqrt(magnetic[0] * magnetic[0]
                + magnetic[1] * magnetic[1] + magnetic[2] * magnetic[2]);
        if (!hasMagneticReading) {
            smoothedFieldStrengthUt = strength;
            hasMagneticReading = true;
        } else {
            smoothedFieldStrengthUt += 0.08f * (strength - smoothedFieldStrengthUt);
        }
        smoothedFieldDeviationUt += 0.08f
                * (Math.abs(strength - smoothedFieldStrengthUt) - smoothedFieldDeviationUt);

        float strengthError = Math.abs(smoothedFieldStrengthUt - expectedFieldStrengthUt)
                / Math.max(20f, expectedFieldStrengthUt);
        float strengthScore = clamp01(1f - strengthError / 0.45f);
        float stabilityScore = clamp01(1f - smoothedFieldDeviationUt / 7f);
        float inclinationScore = 0.5f;
        if (latestAbsoluteRotation != null) {
            float worldX = latestAbsoluteRotation[0] * magnetic[0]
                    + latestAbsoluteRotation[1] * magnetic[1]
                    + latestAbsoluteRotation[2] * magnetic[2];
            float worldY = latestAbsoluteRotation[3] * magnetic[0]
                    + latestAbsoluteRotation[4] * magnetic[1]
                    + latestAbsoluteRotation[5] * magnetic[2];
            float worldZ = latestAbsoluteRotation[6] * magnetic[0]
                    + latestAbsoluteRotation[7] * magnetic[1]
                    + latestAbsoluteRotation[8] * magnetic[2];
            float measuredInclination = (float) Math.toDegrees(
                    Math.atan2(-worldZ, Math.sqrt(worldX * worldX + worldY * worldY)));
            inclinationScore = clamp01(1f
                    - Math.abs(measuredInclination - expectedInclinationDeg) / 35f);
        }
        float accuracyScore;
        if (magneticAccuracy >= SensorManager.SENSOR_STATUS_ACCURACY_HIGH) accuracyScore = 1f;
        else if (magneticAccuracy == SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM) accuracyScore = 0.95f;
        else if (magneticAccuracy == SensorManager.SENSOR_STATUS_ACCURACY_LOW) accuracyScore = 0.85f;
        else accuracyScore = 0.75f;
        magneticQuality = (0.45f * strengthScore + 0.30f * inclinationScore
                + 0.25f * stabilityScore) * accuracyScore;

        int confidenceLevel = magneticConfidenceLevel();
        if (confidenceLevel != lastMagneticConfidenceLevel) {
            lastMagneticConfidenceLevel = confidenceLevel;
            updateStatus();
        }
    }

    private void refreshDirectionLock() {
        boolean initialLock = !gyroAnchoredTracking;
        boolean trustworthy = magneticQuality >= 0.68f;
        boolean clearlyBetter = magneticQuality >= lockedMagneticQuality + 0.12f;
        if (initialLock || trustworthy || clearlyBetter) {
            lockCurrentDirectionToGyroscope();
            return;
        }
        directionLockNeedsRefresh = false;
        stableSinceNs = 0L;
        updateStatus();
    }

    private void lockCurrentDirectionToGyroscope() {
        if (latestAbsoluteRotation == null || latestGameRotation == null) return;
        calibrationBaseRotation = latestAbsoluteRotation.clone();
        gameBaseRotation = latestGameRotation.clone();
        gyroAnchoredTracking = true;
        directionLockNeedsRefresh = false;
        lockedMagneticQuality = magneticQuality;
        stableSinceNs = 0L;
        orientationSamples.clear();
        overlayView.setOrientation(calibrationBaseRotation);
        updateStatus();
    }

    private void enqueueOrientation(long timestamp, float[] matrix) {
        orientationSamples.addLast(new OrientationSample(timestamp, matrix.clone()));
        while (orientationSamples.size() > 64) orientationSamples.removeFirst();
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
        if (sensor.getType() != Sensor.TYPE_MAGNETIC_FIELD) return;
        magneticAccuracy = accuracy;
        updateStatus();
    }

    private void updateStatus() {
        if (statusView == null) return;
        if (calibrationMode) {
            statusView.setText("太阳校准  ·  将真实太阳对准中央准星，再点击“确认校准”");
            return;
        }
        String locationText = usingFallbackLocation
                ? "演示位置：上海（请授权定位）"
                : String.format(Locale.CHINA, "位置：%.4f, %.4f", latitude, longitude);
        String sensorText;
        if (rotationSensor == null) sensorText = "方向传感器：不可用";
        else if (magneticFieldSensor == null) sensorText = "磁场传感器：不可用";
        else sensorText = "室内方向可信度：" + magneticConfidenceText();
        String trackingText;
        if (rotationSensor == null) trackingText = "无法锁定方向";
        else if (gameRotationSensor == null || gyroscopeSensor == null) trackingText = "实时指南针模式";
        else if (!gyroAnchoredTracking) trackingText = "请保持静止，等待锁向";
        else if (directionLockNeedsRefresh) trackingText = "请保持静止，正在重锁";
        else trackingText = "方向已锁定";
        statusView.setText("日迹 AR  ·  黄色曲线为太阳轨迹\n"
                + locationText + "  ·  " + sensorText + "  ·  " + trackingText);
    }

    private int magneticConfidenceLevel() {
        if (!hasMagneticReading) return 0;
        if (magneticQuality >= 0.68f) return 3;
        if (magneticQuality >= 0.42f) return 2;
        return 1;
    }

    private String magneticConfidenceText() {
        int level = magneticConfidenceLevel();
        if (level == 3) return "高";
        if (level == 2) return "一般";
        if (level == 1) return "低（有磁场干扰）";
        return "检测中";
    }

    private static float clamp01(float value) {
        return Math.max(0f, Math.min(1f, value));
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static float[] transpose3x3(float[] matrix) {
        return new float[]{matrix[0], matrix[3], matrix[6],
                matrix[1], matrix[4], matrix[7], matrix[2], matrix[5], matrix[8]};
    }

    private static float[] multiply3x3(float[] a, float[] b) {
        float[] result = new float[9];
        for (int row = 0; row < 3; row++) {
            for (int column = 0; column < 3; column++) {
                result[row * 3 + column] = a[row * 3] * b[column]
                        + a[row * 3 + 1] * b[3 + column]
                        + a[row * 3 + 2] * b[6 + column];
            }
        }
        return result;
    }

    private static final class OrientationSample {
        final long timestampNs;
        final float[] matrix;

        OrientationSample(long timestampNs, float[] matrix) {
            this.timestampNs = timestampNs;
            this.matrix = matrix;
        }
    }
}
