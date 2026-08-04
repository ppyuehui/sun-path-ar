package com.example.lumostrack;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Rect;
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
    private TextView timeView;
    private TextView calibrationStatusView;
    private Button calibrationButton;
    private SeekBar timeSeek;

    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private CameraCharacteristics cameraCharacteristics;
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private long latestCameraFrameTimestampNs;

    private SensorManager sensorManager;
    private Sensor rotationSensor;
    private Sensor gameRotationSensor;
    private final ArrayDeque<OrientationSample> orientationSamples = new ArrayDeque<>();
    private float[] latestAbsoluteRotation;
    private float[] latestGameRotation;
    private float[] calibrationBaseRotation;
    private float[] gameBaseRotation;
    private boolean gyroAnchoredCalibration;
    private int compassAccuracy = SensorManager.SENSOR_STATUS_UNRELIABLE;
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
        locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);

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

        previous.setOnClickListener(v -> {
            liveMode = false;
            clockHandler.removeCallbacks(clockTicker);
            dateOffsetDays--;
            updateSelectedTime();
        });
        next.setOnClickListener(v -> {
            liveMode = false;
            clockHandler.removeCallbacks(clockTicker);
            dateOffsetDays++;
            updateSelectedTime();
        });
        today.setOnClickListener(v -> {
            liveMode = true;
            clockHandler.removeCallbacks(clockTicker);
            syncToNow();
            clockHandler.postDelayed(clockTicker, 1000L);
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
            if (latestGameRotation != null) {
                calibrationBaseRotation = overlayView.getOrientationMatrix();
                gameBaseRotation = latestGameRotation.clone();
                gyroAnchoredCalibration = calibrationBaseRotation != null;
                orientationSamples.clear();
            }
            calibrationMode = false;
            calibrationButton.setText("太阳校准");
            calibrationStatusView.setText(gyroAnchoredCalibration ? "校准：已锁定陀螺仪" : "校准：已保存");
            updateStatus();
        });
        resetCalibration.setOnClickListener(v -> {
            overlayView.setCorrectionQuaternion(new float[]{0f, 0f, 0f, 1f});
            getSharedPreferences("solar_calibration", MODE_PRIVATE).edit().clear().apply();
            gyroAnchoredCalibration = false;
            calibrationBaseRotation = null;
            gameBaseRotation = null;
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
        gyroAnchoredCalibration = false;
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
        if (cameraView.isAvailable()) openCamera(cameraView.getSurfaceTexture());
        startLocationUpdates();
    }

    @Override
    protected void onPause() {
        clockHandler.removeCallbacks(clockTicker);
        clockHandler.removeCallbacks(orientationTicker);
        orientationSamples.clear();
        gyroAnchoredCalibration = false;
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
            cameraCharacteristics = selected;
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
        Rect activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        float[] intrinsics = characteristics.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION);
        float previewRatio = preview.getWidth() / (float) preview.getHeight();
        if (activeArray != null && intrinsics != null && intrinsics.length >= 4) {
            float cropWidth = activeArray.width();
            float cropHeight = activeArray.height();
            if (cropWidth / cropHeight > previewRatio) cropWidth = cropHeight * previewRatio;
            else cropHeight = cropWidth / previewRatio;
            float sensorFovX = (float) Math.toDegrees(2 * Math.atan(cropWidth / (2 * intrinsics[0])));
            float sensorFovY = (float) Math.toDegrees(2 * Math.atan(cropHeight / (2 * intrinsics[1])));
            overlayView.setFieldOfView(sensorFovY, sensorFovX);
        } else if (sensorSize != null && focalLengths != null && focalLengths.length > 0) {
            float cropWidth = sensorSize.getWidth();
            float cropHeight = sensorSize.getHeight();
            if (cropWidth / cropHeight > previewRatio) cropWidth = cropHeight * previewRatio;
            else cropHeight = cropWidth / previewRatio;
            float sensorFovX = (float) Math.toDegrees(2 * Math.atan(cropWidth / (2 * focalLengths[0])));
            float sensorFovY = (float) Math.toDegrees(2 * Math.atan(cropHeight / (2 * focalLengths[0])));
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
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                int[] distortionModes = cameraCharacteristics == null ? null
                        : cameraCharacteristics.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES);
                if (contains(distortionModes, CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY)) {
                    request.set(CaptureRequest.DISTORTION_CORRECTION_MODE,
                            CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY);
                }
            }
            int[] videoStabilizationModes = cameraCharacteristics == null ? null
                    : cameraCharacteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES);
            if (contains(videoStabilizationModes, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)) {
                request.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
            }
            int[] opticalStabilizationModes = cameraCharacteristics == null ? null
                    : cameraCharacteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
            if (contains(opticalStabilizationModes, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)) {
                request.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF);
            }
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                request.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1.0f);
            }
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
        GeomagneticField field = new GeomagneticField((float) latitude, (float) longitude,
                altitudeMeters, System.currentTimeMillis());
        declinationDegrees = field.getDeclination();
        usingFallbackLocation = false;
        overlayView.setLocation(latitude, longitude, declinationDegrees);
        updateStatus();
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
            if (!gyroAnchoredCalibration) enqueueOrientation(event.timestamp, matrix);
        } else if (event.sensor.getType() == Sensor.TYPE_GAME_ROTATION_VECTOR) {
            SensorManager.getRotationMatrixFromVector(matrix, event.values);
            latestGameRotation = matrix;
            if (gyroAnchoredCalibration && calibrationBaseRotation != null && gameBaseRotation != null) {
                float[] relative = multiply3x3(transpose3x3(gameBaseRotation), matrix);
                enqueueOrientation(event.timestamp, multiply3x3(calibrationBaseRotation, relative));
            }
        }
    }

    private void enqueueOrientation(long timestamp, float[] matrix) {
        orientationSamples.addLast(new OrientationSample(timestamp, matrix.clone()));
        while (orientationSamples.size() > 64) orientationSamples.removeFirst();
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
        if (sensor.getType() != Sensor.TYPE_ROTATION_VECTOR) return;
        compassAccuracy = accuracy;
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
        else if (compassAccuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW) sensorText = "指南针精度低，请画 8 字校准";
        else if (compassAccuracy == SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM) sensorText = "指南针精度：中";
        else sensorText = "指南针精度：高";
        statusView.setText("日迹 AR  ·  黄色曲线为太阳轨迹\n" + locationText + "  ·  " + sensorText);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static boolean contains(int[] values, int target) {
        if (values == null) return false;
        for (int value : values) if (value == target) return true;
        return false;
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
