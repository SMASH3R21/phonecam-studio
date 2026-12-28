package com.phonecam.studio;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Range;
import android.util.Size;
import android.view.Surface;
import android.view.TextureView;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Pure Camera2 hardware-JPEG streamer feeding TextureView preview and WebSocket packets.
 */
public class Camera2Streamer {
    public interface FrameCallback {
        void onJpeg(byte[] jpegBytes, int width, int height, int sensorOrientation, boolean rear);
    }

    private final Context context;
    private final TextureView textureView;
    private final FrameCallback callback;
    private final CameraManager manager;

    private HandlerThread bgThread;
    private Handler bgHandler;
    private CameraDevice cameraDevice;
    private CameraCaptureSession session;
    private CaptureRequest.Builder previewBuilder;
    private ImageReader jpegReader;
    private CameraCharacteristics activeChars;

    private volatile boolean rearCamera = true;
    private volatile boolean torchOn = false;
    private volatile boolean streaming = false;
    private volatile int jpegQuality = 80;
    private volatile int targetFps = 30;
    private volatile int targetWidth = 1280;
    private volatile int targetHeight = 720;
    private volatile float zoomRatio = 1.0f;
    private volatile float exposureEv = 0.0f;
    private volatile int sensorOrientation = 90;
    private long lastEmitNs = 0L;

    public Camera2Streamer(Context context, TextureView textureView, FrameCallback callback) {
        this.context = context;
        this.textureView = textureView;
        this.callback = callback;
        this.manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
    }

    public void start() {
        if (bgThread == null) {
            bgThread = new HandlerThread("phonecam-cam2");
            bgThread.start();
            bgHandler = new Handler(bgThread.getLooper());
        }
        if (textureView.isAvailable()) {
            openCamera();
        } else {
            textureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) { openCamera(); }
                @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {}
                @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) { closeCamera(); return true; }
                @Override public void onSurfaceTextureUpdated(SurfaceTexture st) {}
            });
        }
    }

    public void setStreaming(boolean enabled) {
        this.streaming = enabled;
    }

    public void flipCamera() {
        rearCamera = !rearCamera;
        reopen();
    }

    public void setFacing(boolean rear) {
        if (this.rearCamera != rear) {
            this.rearCamera = rear;
            reopen();
        }
    }

    public void setResolutionPreset(String preset) {
        int nw = 1280, nh = 720;
        if ("480p".equals(preset)) { nw = 854; nh = 480; }
        else if ("1080p".equals(preset)) { nw = 1920; nh = 1080; }
        else if ("4k".equals(preset)) { nw = 3840; nh = 2160; }
        if (nw != targetWidth || nh != targetHeight) {
            targetWidth = nw;
            targetHeight = nh;
            reopen();
        }
    }

    public void setFps(int fps) {
        this.targetFps = Math.max(5, Math.min(60, fps));
    }

    public void setQuality(int q) {
        this.jpegQuality = Math.max(35, Math.min(95, q));
        updateRepeatingRequest();
    }

    public void setTorch(boolean on) {
        this.torchOn = on;
        updateRepeatingRequest();
    }

    public void setZoom(float ratio) {
        this.zoomRatio = Math.max(1.0f, Math.min(5.0f, ratio));
        updateRepeatingRequest();
    }

    public void setExposureEv(float ev) {
        this.exposureEv = Math.max(-2.0f, Math.min(2.0f, ev));
        updateRepeatingRequest();
    }

    public void triggerFocus(float normX, float normY) {
        if (previewBuilder == null || activeChars == null || session == null) return;
        Rect activeArray = activeChars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (activeArray == null) return;
        int cx = (int) (Math.max(0f, Math.min(1f, normX)) * activeArray.width());
        int cy = (int) (Math.max(0f, Math.min(1f, normY)) * activeArray.height());
        int half = Math.max(40, Math.min(activeArray.width(), activeArray.height()) / 10);
        Rect r = new Rect(
                Math.max(0, cx - half),
                Math.max(0, cy - half),
                Math.min(activeArray.width(), cx + half),
                Math.min(activeArray.height(), cy + half)
        );
        MeteringRectangle mr = new MeteringRectangle(r, MeteringRectangle.METERING_WEIGHT_MAX);
        previewBuilder.set(CaptureRequest.CONTROL_AF_REGIONS, new MeteringRectangle[]{mr});
        previewBuilder.set(CaptureRequest.CONTROL_AE_REGIONS, new MeteringRectangle[]{mr});
        previewBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
        try {
            session.capture(previewBuilder.build(), null, bgHandler);
            previewBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
        } catch (CameraAccessException ignored) {}
    }

    private void reopen() {
        closeCamera();
        if (textureView.isAvailable()) openCamera();
    }

    private String pickCameraId() throws CameraAccessException {
        int desired = rearCamera ? CameraCharacteristics.LENS_FACING_BACK : CameraCharacteristics.LENS_FACING_FRONT;
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics cc = manager.getCameraCharacteristics(id);
            Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == desired) {
                return id;
            }
        }
        String[] list = manager.getCameraIdList();
        return list.length > 0 ? list[0] : null;
    }

    private Size chooseBestSize(Size[] choices, int wantW, int wantH) {
        if (choices == null || choices.length == 0) return new Size(1280, 720);
        Size best = choices[0];
        long bestDiff = Long.MAX_VALUE;
        for (Size s : choices) {
            long diff = Math.abs((long) s.getWidth() - wantW) + Math.abs((long) s.getHeight() - wantH);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = s;
            }
        }
        return best;
    }

    @SuppressLint("MissingPermission")
    private void openCamera() {
        try {
            String camId = pickCameraId();
            if (camId == null) return;
            activeChars = manager.getCameraCharacteristics(camId);
            Integer ori = activeChars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = ori != null ? ori : 90;

            StreamConfigurationMap map = activeChars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size chosen = map != null
                    ? chooseBestSize(map.getOutputSizes(ImageFormat.JPEG), targetWidth, targetHeight)
                    : new Size(targetWidth, targetHeight);

            if (jpegReader != null) jpegReader.close();
            jpegReader = ImageReader.newInstance(chosen.getWidth(), chosen.getHeight(), ImageFormat.JPEG, 2);
            jpegReader.setOnImageAvailableListener(reader -> {
                Image img = reader.acquireLatestImage();
                if (img == null) return;
                try {
                    if (!streaming) return;
                    long minGap = 1_000_000_000L / targetFps;
                    long now = System.nanoTime();
                    if (now - lastEmitNs < minGap) return;
                    lastEmitNs = now;

                    ByteBuffer buf = img.getPlanes()[0].getBuffer();
                    byte[] bytes = new byte[buf.remaining()];
                    buf.get(bytes);
                    callback.onJpeg(bytes, img.getWidth(), img.getHeight(), sensorOrientation, rearCamera);
                } finally {
                    img.close();
                }
            }, bgHandler);

            manager.openCamera(camId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice device) {
                    cameraDevice = device;
                    createSession(chosen);
                }
                @Override
                public void onDisconnected(CameraDevice device) {
                    device.close();
                    cameraDevice = null;
                }
                @Override
                public void onError(CameraDevice device, int error) {
                    device.close();
                    cameraDevice = null;
                }
            }, bgHandler);
        } catch (Exception ignored) {}
    }

    private void createSession(Size previewSize) {
        try {
            SurfaceTexture st = textureView.getSurfaceTexture();
            if (st == null || cameraDevice == null || jpegReader == null) return;
            st.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            Surface previewSurface = new Surface(st);
            Surface jpegSurface = jpegReader.getSurface();

            previewBuilder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            previewBuilder.addTarget(previewSurface);
            previewBuilder.addTarget(jpegSurface);
            applyControlsToBuilder(previewBuilder);

            cameraDevice.createCaptureSession(
                    Arrays.asList(previewSurface, jpegSurface),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession s) {
                            session = s;
                            updateRepeatingRequest();
                        }
                        @Override
                        public void onConfigureFailed(CameraCaptureSession s) {}
                    },
                    bgHandler
            );
        } catch (CameraAccessException ignored) {}
    }

    private void applyControlsToBuilder(CaptureRequest.Builder builder) {
        if (activeChars == null) return;
        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        builder.set(CaptureRequest.JPEG_QUALITY, (byte) jpegQuality);

        Boolean hasFlash = activeChars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
        if (Boolean.TRUE.equals(hasFlash)) {
            builder.set(CaptureRequest.FLASH_MODE,
                    torchOn ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Range<Float> zRange = activeChars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
            if (zRange != null) {
                float clamped = Math.max(zRange.getLower(), Math.min(zRange.getUpper(), zoomRatio));
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clamped);
            }
        }

        Range<Integer> aeRange = activeChars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        android.util.Rational step = activeChars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        if (aeRange != null && step != null && step.floatValue() > 0f) {
            int idx = Math.round(exposureEv / step.floatValue());
            idx = Math.max(aeRange.getLower(), Math.min(aeRange.getUpper(), idx));
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, idx);
        }
    }

    private void updateRepeatingRequest() {
        if (session == null || previewBuilder == null) return;
        try {
            applyControlsToBuilder(previewBuilder);
            session.setRepeatingRequest(previewBuilder.build(), null, bgHandler);
        } catch (CameraAccessException | IllegalStateException ignored) {}
    }

    public void closeCamera() {
        try { if (session != null) session.close(); } catch (Exception ignored) {}
        session = null;
        try { if (cameraDevice != null) cameraDevice.close(); } catch (Exception ignored) {}
        cameraDevice = null;
        try { if (jpegReader != null) jpegReader.close(); } catch (Exception ignored) {}
        jpegReader = null;
    }

    public void release() {
        streaming = false;
        closeCamera();
        if (bgThread != null) {
            bgThread.quitSafely();
            bgThread = null;
            bgHandler = null;
        }
    }
}
