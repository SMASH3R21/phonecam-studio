package com.phonecam.studio;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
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
import android.view.WindowManager;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Pure Camera2 streamer using TEMPLATE_PREVIEW + separate preview/JPEG sizes,
 * proper TextureView aspect-ratio transform, and surfaced errors (never silent black screen).
 */
public class Camera2Streamer {
    public interface FrameCallback {
        void onJpeg(byte[] jpegBytes, int width, int height, int sensorOrientation, boolean rear);
    }

    public interface ErrorCallback {
        void onError(String message);
    }

    private final Context context;
    private final TextureView textureView;
    private final FrameCallback callback;
    private final ErrorCallback errorCallback;
    private final CameraManager manager;

    private HandlerThread bgThread;
    private Handler bgHandler;
    private CameraDevice cameraDevice;
    private CameraCaptureSession session;
    private CaptureRequest.Builder previewBuilder;
    private ImageReader jpegReader;
    private CameraCharacteristics activeChars;
    private Size activePreviewSize;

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
    private volatile boolean usePreviewOnlyFallback = false;
    private long lastEmitNs = 0L;

    public Camera2Streamer(
            Context context,
            TextureView textureView,
            FrameCallback callback,
            ErrorCallback errorCallback
    ) {
        this.context = context;
        this.textureView = textureView;
        this.callback = callback;
        this.errorCallback = errorCallback;
        this.manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
    }

    private void emitError(String msg) {
        if (errorCallback != null) errorCallback.onError(msg);
    }

    public void start() {
        if (bgThread == null) {
            bgThread = new HandlerThread("phonecam-cam2");
            bgThread.start();
            bgHandler = new Handler(bgThread.getLooper());
        }
        textureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                openCamera();
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                if (activePreviewSize != null) configureTransform(w, h, activePreviewSize);
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                closeCamera();
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {}
        });
        if (textureView.isAvailable() && cameraDevice == null) {
            openCamera();
        }
    }

    public void setStreaming(boolean enabled) {
        this.streaming = enabled;
    }

    public void flipCamera() {
        rearCamera = !rearCamera;
        usePreviewOnlyFallback = false;
        reopen();
    }

    public void setFacing(boolean rear) {
        if (this.rearCamera != rear) {
            this.rearCamera = rear;
            usePreviewOnlyFallback = false;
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
        } catch (CameraAccessException | IllegalStateException ignored) {}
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

    private Size chooseBestSize(Size[] choices, int wantW, int wantH, int maxPixels) {
        if (choices == null || choices.length == 0) return new Size(1280, 720);
        Size best = null;
        long bestDiff = Long.MAX_VALUE;
        for (Size s : choices) {
            long px = (long) s.getWidth() * s.getHeight();
            if (px > maxPixels) continue;
            long diff = Math.abs((long) s.getWidth() - wantW) + Math.abs((long) s.getHeight() - wantH);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = s;
            }
        }
        if (best != null) return best;
        return choices[0];
    }

    private void configureTransform(int viewWidth, int viewHeight, Size bufferSize) {
        if (viewWidth <= 0 || viewHeight <= 0 || bufferSize == null) return;
        WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        int rotation = wm != null && wm.getDefaultDisplay() != null ? wm.getDefaultDisplay().getRotation() : Surface.ROTATION_0;

        Matrix matrix = new Matrix();
        RectF viewRect = new RectF(0, 0, viewWidth, viewHeight);
        RectF bufRect = new RectF(0, 0, bufferSize.getHeight(), bufferSize.getWidth());
        float cx = viewRect.centerX();
        float cy = viewRect.centerY();

        if (Surface.ROTATION_90 == rotation || Surface.ROTATION_270 == rotation) {
            bufRect.offset(cx - bufRect.centerX(), cy - bufRect.centerY());
            matrix.setRectToRect(viewRect, bufRect, Matrix.ScaleToFit.FILL);
            float scale = Math.max(
                    (float) viewHeight / bufferSize.getHeight(),
                    (float) viewWidth / bufferSize.getWidth()
            );
            matrix.postScale(scale, scale, cx, cy);
            matrix.postRotate(90 * (rotation - 2), cx, cy);
        } else {
            // Portrait: preserve aspect ratio cleanly inside TextureView (center-crop)
            float bufAspect = (float) bufferSize.getHeight() / Math.max(1f, bufferSize.getWidth());
            float viewAspect = (float) viewWidth / Math.max(1f, viewHeight);
            float scaleX = 1f, scaleY = 1f;
            if (bufAspect > viewAspect) {
                scaleX = bufAspect / viewAspect;
            } else {
                scaleY = viewAspect / bufAspect;
            }
            matrix.setScale(scaleX, scaleY, cx, cy);
            if (Surface.ROTATION_180 == rotation) {
                matrix.postRotate(180, cx, cy);
            }
        }
        textureView.post(() -> textureView.setTransform(matrix));
    }

    @SuppressLint("MissingPermission")
    private void openCamera() {
        if (bgHandler == null) return;
        try {
            String camId = pickCameraId();
            if (camId == null) {
                emitError("No camera found on this device.");
                return;
            }
            activeChars = manager.getCameraCharacteristics(camId);
            Integer ori = activeChars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = ori != null ? ori : 90;

            StreamConfigurationMap map = activeChars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            int maxPx = targetWidth * targetHeight + 100_000;
            Size previewSize = map != null
                    ? chooseBestSize(map.getOutputSizes(SurfaceTexture.class), targetWidth, targetHeight, 1920 * 1080)
                    : new Size(1280, 720);
            Size jpegSize = map != null
                    ? chooseBestSize(map.getOutputSizes(ImageFormat.JPEG), targetWidth, targetHeight, Math.max(1280 * 720, maxPx))
                    : new Size(1280, 720);
            activePreviewSize = previewSize;
            configureTransform(textureView.getWidth(), textureView.getHeight(), previewSize);

            if (jpegReader != null) jpegReader.close();
            jpegReader = ImageReader.newInstance(jpegSize.getWidth(), jpegSize.getHeight(), ImageFormat.JPEG, 2);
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
                    createSession(previewSize);
                }

                @Override
                public void onDisconnected(CameraDevice device) {
                    device.close();
                    cameraDevice = null;
                    emitError("Camera disconnected.");
                }

                @Override
                public void onError(CameraDevice device, int error) {
                    device.close();
                    cameraDevice = null;
                    emitError("Camera hardware error (code " + error + "). Close other camera apps and retry.");
                }
            }, bgHandler);
        } catch (SecurityException se) {
            emitError("Camera permission denied. Allow Camera access in Android Settings.");
        } catch (Exception e) {
            emitError("Camera open failed: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
        }
    }

    private void createSession(Size previewSize) {
        try {
            SurfaceTexture st = textureView.getSurfaceTexture();
            if (st == null || cameraDevice == null) return;
            st.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            Surface previewSurface = new Surface(st);

            previewBuilder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            previewBuilder.addTarget(previewSurface);
            java.util.List<Surface> targets;
            if (!usePreviewOnlyFallback && jpegReader != null) {
                Surface jpegSurface = jpegReader.getSurface();
                previewBuilder.addTarget(jpegSurface);
                targets = Arrays.asList(previewSurface, jpegSurface);
            } else {
                targets = Arrays.asList(previewSurface);
            }
            applyControlsToBuilder(previewBuilder);

            cameraDevice.createCaptureSession(
                    targets,
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession s) {
                            session = s;
                            updateRepeatingRequest();
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession s) {
                            if (!usePreviewOnlyFallback) {
                                usePreviewOnlyFallback = true;
                                emitError("Camera JPEG stream unsupported at this size; retrying preview mode.");
                                createSession(previewSize);
                            } else {
                                emitError("Camera session configuration failed.");
                            }
                        }
                    },
                    bgHandler
            );
        } catch (Exception e) {
            emitError("Camera session error: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
        }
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
