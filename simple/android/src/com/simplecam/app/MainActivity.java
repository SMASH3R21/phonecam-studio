package com.simplecam.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Size;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.json.JSONObject;

public class MainActivity extends Activity {
    private static final int REQ_CAM = 101;
    private static final int DISCOVERY_PORT = 47475;
    private static final int DEFAULT_PORT = 8765;

    private TextureView preview;
    private TextView statusText;
    private TextView noteText;
    private Button btnConnect;
    private LinearLayout topBar;
    private LinearLayout bottomBar;

    private SharedPreferences prefs;
    private String foundPcName = "";
    private String foundPcIp = "";
    private int foundPcPort = DEFAULT_PORT;
    private String manualIp = "";

    private HandlerThread camThread;
    private Handler camHandler;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private CameraDevice camDevice;
    private CameraCaptureSession camSession;
    private ImageReader jpegReader;
    private Size activePreviewSize;
    private boolean rearCamera = true;
    private volatile boolean streaming = false;
    private volatile boolean listening = true;
    private long lastSendNs = 0L;

    private SimpleWs ws;
    private WifiManager.MulticastLock mcastLock;
    private DatagramSocket discoverySocket;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("simplecam", MODE_PRIVATE);
        manualIp = prefs.getString("manual_ip", "");
        buildUi();
        startDiscovery();
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera();
        } else {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAM);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED && camDevice == null) {
            startCamera();
        }
    }

    @Override
    protected void onPause() {
        if (!streaming) closeCamera();
        super.onPause();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable bg(int color, int stroke, int radDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radDp));
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }

    private Button makeBtn(String label, int fill, int textCol, int stroke, int padH, int padV) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(48));
        b.setMinimumHeight(dp(48));
        b.setTextColor(textCol);
        b.setTextSize(15f);
        b.setTypeface(null, Typeface.BOLD);
        b.setBackground(bg(fill, stroke, 999));
        b.setPadding(dp(padH), dp(padV), dp(padH), dp(padV));
        return b;
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        preview = new TextureView(this);
        root.addView(preview, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Top bar
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.VERTICAL);
        topBar.setBackgroundColor(0xAA0B0F16);
        topBar.setPadding(dp(16), dp(12), dp(16), dp(12));

        statusText = new TextView(this);
        statusText.setText("Looking for your PC…");
        statusText.setTextColor(0xFFF8FAFC);
        statusText.setTextSize(16f);
        statusText.setTypeface(null, Typeface.BOLD);
        statusText.setSingleLine(true);
        statusText.setEllipsize(TextUtils.TruncateAt.END);
        topBar.addView(statusText);

        noteText = new TextView(this);
        noteText.setText("Open SimpleCam.exe on your PC (same Wi-Fi or USB cable).");
        noteText.setTextColor(0xFFCBD5E1);
        noteText.setTextSize(12.5f);
        noteText.setPadding(0, dp(3), 0, 0);
        topBar.addView(noteText);

        root.addView(topBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        // Bottom simple controls: [Flip]  [ CONNECT ]  [IP]
        bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setGravity(Gravity.CENTER_VERTICAL);
        bottomBar.setBackgroundColor(0xCC0B0F16);
        bottomBar.setPadding(dp(14), dp(14), dp(14), dp(20));

        Button btnFlip = makeBtn("Flip", 0xFF1E293B, 0xFFF8FAFC, 0xFF475569, 14, 10);
        btnFlip.setOnClickListener(v -> {
            rearCamera = !rearCamera;
            closeCamera();
            openCamera();
        });

        btnConnect = makeBtn("CONNECT", 0xFF38BDF8, 0xFF061826, 0xFFFFFFFF, 18, 12);
        btnConnect.setTextSize(16f);
        btnConnect.setMinHeight(dp(54));
        btnConnect.setMinimumHeight(dp(54));
        btnConnect.setOnClickListener(v -> {
            if (streaming) stopStreaming("Ready");
            else autoConnect();
        });

        Button btnIp = makeBtn("IP", 0xFF1E293B, 0xFFF8FAFC, 0xFF475569, 14, 10);
        btnIp.setOnClickListener(v -> askManualIp());

        LinearLayout.LayoutParams sideLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        sideLp.setMargins(dp(5), 0, dp(5), 0);
        LinearLayout.LayoutParams mainLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f);
        mainLp.setMargins(dp(6), 0, dp(6), 0);

        bottomBar.addView(btnFlip, sideLp);
        bottomBar.addView(btnConnect, mainLp);
        bottomBar.addView(btnIp, sideLp);

        root.addView(bottomBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        // Android 15+ edge-to-edge safe insets
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int t = 0, b = 0, l = 0, r = 0;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.graphics.Insets sys = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                t = sys.top; b = sys.bottom; l = sys.left; r = sys.right;
            } else {
                t = insets.getSystemWindowInsetTop();
                b = insets.getSystemWindowInsetBottom();
                l = insets.getSystemWindowInsetLeft();
                r = insets.getSystemWindowInsetRight();
            }
            topBar.setPadding(dp(16) + l, dp(10) + t, dp(16) + r, dp(10));
            bottomBar.setPadding(dp(14) + l, dp(12), dp(14) + r, dp(14) + b);
            return insets;
        });

        setContentView(root);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera();
        } else {
            statusText.setText("Camera permission needed");
            noteText.setText("Allow Camera in Android Settings, then reopen SimpleCam.");
        }
    }

    private void startDiscovery() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                mcastLock = wm.createMulticastLock("simplecam");
                mcastLock.setReferenceCounted(false);
                mcastLock.acquire();
            }
        } catch (Exception ignored) {}

        new Thread(() -> {
            try {
                discoverySocket = new DatagramSocket(DISCOVERY_PORT);
                discoverySocket.setBroadcast(true);
                byte[] buf = new byte[512];
                while (listening) {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    discoverySocket.receive(pkt);
                    String msg = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8).trim();
                    if (msg.startsWith("SIMPLECAM|")) {
                        String[] parts = msg.split("\\|");
                        if (parts.length >= 4) {
                            String name = parts[1];
                            int p = DEFAULT_PORT;
                            try { p = Integer.parseInt(parts[2]); } catch (Exception ignored) {}
                            String ip = parts[3];
                            if (ip.isEmpty() || "127.0.0.1".equals(ip)) {
                                ip = pkt.getAddress().getHostAddress();
                            }
                            foundPcName = name;
                            foundPcIp = ip;
                            foundPcPort = p;
                            ui.post(() -> {
                                if (!streaming) {
                                    statusText.setText("Found: " + foundPcName + " ✓");
                                    noteText.setText("Tap CONNECT to use your phone as a webcam.");
                                }
                            });
                        }
                    }
                }
            } catch (Exception ignored) {}
        }, "simplecam-discover").start();
    }

    private boolean isUsbAvailable() {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL("http://127.0.0.1:" + DEFAULT_PORT + "/ping").openConnection();
            conn.setConnectTimeout(350);
            conn.setReadTimeout(350);
            int code = conn.getResponseCode();
            conn.disconnect();
            return code == 200;
        } catch (Exception e) {
            return false;
        }
    }

    private void autoConnect() {
        statusText.setText("Connecting…");
        noteText.setText("Checking USB cable and Wi-Fi…");
        btnConnect.setEnabled(false);

        new Thread(() -> {
            // 1. Check USB first (fastest!)
            if (isUsbAvailable()) {
                ui.post(() -> connectTo("127.0.0.1", DEFAULT_PORT, "usb"));
                return;
            }
            // 2. Use auto-discovered Wi-Fi PC
            if (!foundPcIp.isEmpty()) {
                ui.post(() -> connectTo(foundPcIp, foundPcPort, "wifi"));
                return;
            }
            // 3. Fallback to saved manual IP if user entered one before
            if (!manualIp.isEmpty()) {
                ui.post(() -> connectTo(manualIp, DEFAULT_PORT, "wifi"));
                return;
            }
            ui.post(() -> {
                btnConnect.setEnabled(true);
                statusText.setText("PC not found yet");
                noteText.setText("Make sure SimpleCam.exe is open on the same Wi-Fi, or tap IP to type the PC number shown on screen.");
            });
        }, "simplecam-pick").start();
    }

    private void connectTo(String targetIp, int targetPort, String mode) {
        streaming = true;
        btnConnect.setEnabled(true);
        btnConnect.setText("STOP");
        btnConnect.setBackground(bg(0xFFEF4444, 0xFFFECACA, 999));
        btnConnect.setTextColor(Color.WHITE);
        statusText.setText("Connecting to " + ("usb".equals(mode) ? "USB PC" : targetIp) + "…");

        ws = new SimpleWs(targetIp, targetPort, new SimpleWs.Listener() {
            @Override
            public void onOpen() {
                try {
                    JSONObject hello = new JSONObject();
                    hello.put("type", "hello");
                    hello.put("name", Build.MODEL);
                    hello.put("transport", mode);
                    ws.sendText(hello.toString());
                } catch (Exception ignored) {}
                ui.post(() -> {
                    statusText.setText("LIVE · " + ("usb".equals(mode) ? "USB" : (foundPcName.isEmpty() ? targetIp : foundPcName)));
                    noteText.setText("Streaming video to your PC. Tap STOP when finished.");
                });
            }

            @Override
            public void onText(String text) {
                if (text.contains("\"flip\"")) {
                    ui.post(() -> {
                        rearCamera = !rearCamera;
                        closeCamera();
                        openCamera();
                    });
                }
            }

            @Override
            public void onClose(String reason) {
                ui.post(() -> {
                    if (streaming) {
                        stopStreaming("Not connected");
                        noteText.setText("Could not reach PC (" + reason + "). Check SimpleCam.exe is open.");
                    }
                });
            }
        });
        ws.connect();
    }

    private void stopStreaming(String label) {
        streaming = false;
        if (ws != null) {
            SimpleWs old = ws;
            ws = null;
            old.close();
        }
        btnConnect.setEnabled(true);
        btnConnect.setText("CONNECT");
        btnConnect.setBackground(bg(0xFF38BDF8, 0xFFFFFFFF, 999));
        btnConnect.setTextColor(0xFF061826);
        statusText.setText(foundPcName.isEmpty() ? label : ("Found: " + foundPcName + " ✓"));
    }

    private void askManualIp() {
        EditText input = new EditText(this);
        input.setHint("e.g. 192.168.1.10");
        input.setText(manualIp.isEmpty() ? foundPcIp : manualIp);
        input.setPadding(dp(18), dp(14), dp(18), dp(14));
        new AlertDialog.Builder(this)
                .setTitle("PC Number (only if not auto-found)")
                .setMessage("Type the number shown on SimpleCam on your PC:")
                .setView(input)
                .setPositiveButton("Save & Connect", (d, w) -> {
                    manualIp = input.getText().toString().trim();
                    prefs.edit().putString("manual_ip", manualIp).apply();
                    if (!manualIp.isEmpty()) {
                        if (streaming) stopStreaming("Ready");
                        connectTo(manualIp, DEFAULT_PORT, "wifi");
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // --- Camera2 ---
    private void startCamera() {
        if (camThread == null) {
            camThread = new HandlerThread("simplecam-cam");
            camThread.start();
            camHandler = new Handler(camThread.getLooper());
        }
        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) { openCamera(); }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                if (activePreviewSize != null) applyMatrix(w, h, activePreviewSize);
            }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) { closeCamera(); return true; }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) {}
        });
        if (preview.isAvailable()) openCamera();
    }

    private void applyMatrix(int vw, int vh, Size buf) {
        if (vw <= 0 || vh <= 0 || buf == null) return;
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        int rot = (wm != null && wm.getDefaultDisplay() != null) ? wm.getDefaultDisplay().getRotation() : Surface.ROTATION_0;
        Matrix m = new Matrix();
        float cx = vw / 2f, cy = vh / 2f;
        if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
            RectF vr = new RectF(0, 0, vw, vh);
            RectF br = new RectF(0, 0, buf.getHeight(), buf.getWidth());
            br.offset(cx - br.centerX(), cy - br.centerY());
            m.setRectToRect(vr, br, Matrix.ScaleToFit.FILL);
            float sc = Math.max((float) vh / buf.getHeight(), (float) vw / buf.getWidth());
            m.postScale(sc, sc, cx, cy);
            m.postRotate(90 * (rot - 2), cx, cy);
        } else {
            float ba = (float) buf.getHeight() / Math.max(1f, buf.getWidth());
            float va = (float) vw / Math.max(1f, vh);
            if (ba > va) m.setScale(ba / va, 1f, cx, cy);
            else m.setScale(1f, va / ba, cx, cy);
        }
        preview.post(() -> preview.setTransform(m));
    }

    private Size pickSize(Size[] list, int wantW, int wantH) {
        if (list == null || list.length == 0) return new Size(1280, 720);
        Size best = list[0];
        long diff = Long.MAX_VALUE;
        for (Size s : list) {
            if ((long) s.getWidth() * s.getHeight() > 1920 * 1080) continue;
            long d = Math.abs((long) s.getWidth() - wantW) + Math.abs((long) s.getHeight() - wantH);
            if (d < diff) { diff = d; best = s; }
        }
        return best;
    }

    @SuppressLint("MissingPermission")
    private void openCamera() {
        if (camHandler == null) return;
        try {
            CameraManager cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
            int want = rearCamera ? CameraCharacteristics.LENS_FACING_BACK : CameraCharacteristics.LENS_FACING_FRONT;
            String id = null;
            for (String cid : cm.getCameraIdList()) {
                Integer f = cm.getCameraCharacteristics(cid).get(CameraCharacteristics.LENS_FACING);
                if (f != null && f == want) { id = cid; break; }
            }
            if (id == null && cm.getCameraIdList().length > 0) id = cm.getCameraIdList()[0];
            if (id == null) return;

            StreamConfigurationMap map = cm.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size pSize = map != null ? pickSize(map.getOutputSizes(SurfaceTexture.class), 1280, 720) : new Size(1280, 720);
            Size jSize = map != null ? pickSize(map.getOutputSizes(ImageFormat.JPEG), 1280, 720) : new Size(1280, 720);
            activePreviewSize = pSize;
            applyMatrix(preview.getWidth(), preview.getHeight(), pSize);

            if (jpegReader != null) jpegReader.close();
            jpegReader = ImageReader.newInstance(jSize.getWidth(), jSize.getHeight(), ImageFormat.JPEG, 2);
            jpegReader.setOnImageAvailableListener(reader -> {
                Image img = reader.acquireLatestImage();
                if (img == null) return;
                try {
                    if (!streaming || ws == null || !ws.isOpen()) return;
                    long now = System.nanoTime();
                    if (now - lastSendNs < 40_000_000L) return; // ~25 fps smooth & cool
                    lastSendNs = now;
                    ByteBuffer buf = img.getPlanes()[0].getBuffer();
                    byte[] bytes = new byte[buf.remaining()];
                    buf.get(bytes);
                    ws.sendBinary(bytes);
                } finally {
                    img.close();
                }
            }, camHandler);

            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice dev) {
                    camDevice = dev;
                    try {
                        SurfaceTexture st = preview.getSurfaceTexture();
                        if (st == null) return;
                        st.setDefaultBufferSize(pSize.getWidth(), pSize.getHeight());
                        Surface ps = new Surface(st);
                        Surface js = jpegReader.getSurface();
                        CaptureRequest.Builder req = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                        req.addTarget(ps);
                        req.addTarget(js);
                        req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                        req.set(CaptureRequest.JPEG_QUALITY, (byte) 78);
                        dev.createCaptureSession(Arrays.asList(ps, js), new CameraCaptureSession.StateCallback() {
                            @Override public void onConfigured(CameraCaptureSession s) {
                                camSession = s;
                                try { s.setRepeatingRequest(req.build(), null, camHandler); } catch (Exception ignored) {}
                            }
                            @Override public void onConfigureFailed(CameraCaptureSession s) {
                                ui.post(() -> noteText.setText("Camera preview setup failed on this lens. Try Flip."));
                            }
                        }, camHandler);
                    } catch (Exception e) {
                        ui.post(() -> noteText.setText("Camera error: " + e.getMessage()));
                    }
                }
                @Override public void onDisconnected(CameraDevice dev) { dev.close(); camDevice = null; }
                @Override public void onError(CameraDevice dev, int err) {
                    dev.close();
                    camDevice = null;
                    ui.post(() -> noteText.setText("Camera busy or unavailable (error " + err + ")."));
                }
            }, camHandler);
        } catch (Exception e) {
            ui.post(() -> noteText.setText("Could not open camera: " + e.getMessage()));
        }
    }

    private void closeCamera() {
        try { if (camSession != null) camSession.close(); } catch (Exception ignored) {}
        camSession = null;
        try { if (camDevice != null) camDevice.close(); } catch (Exception ignored) {}
        camDevice = null;
        try { if (jpegReader != null) jpegReader.close(); } catch (Exception ignored) {}
        jpegReader = null;
    }

    @Override
    protected void onDestroy() {
        listening = false;
        stopStreaming("Stopped");
        closeCamera();
        try { if (discoverySocket != null) discoverySocket.close(); } catch (Exception ignored) {}
        try { if (mcastLock != null && mcastLock.isHeld()) mcastLock.release(); } catch (Exception ignored) {}
        if (camThread != null) {
            camThread.quitSafely();
            camThread = null;
        }
        super.onDestroy();
    }
}
