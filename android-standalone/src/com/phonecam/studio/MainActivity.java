package com.phonecam.studio;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

public class MainActivity extends Activity {
    private static final int REQ_PERMS = 1001;

    private SharedPreferences prefs;
    private String deviceId;
    private String transport;
    private String host;
    private int port;
    private String token;
    private String deviceName;
    private boolean trustLocalCert;

    private TextureView textureView;
    private TextView statusPill;
    private TextView statsPill;
    private Button btnStream;
    private Button btnTorch;
    private Button btnMic;
    private FrameLayout dimOverlay;

    private Camera2Streamer camera;
    private MicPcmStreamer mic;
    private SimpleWebSocket ws;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicInteger videoSeq = new AtomicInteger(0);
    private final AtomicInteger audioSeq = new AtomicInteger(0);

    private boolean streaming = false;
    private boolean torchOn = false;
    private boolean micOn = false;
    private int frameCount = 0;
    private long lastFpsTick = System.currentTimeMillis();
    private long lastRttMs = 0L;

    private final Runnable pingTask = new Runnable() {
        @Override
        public void run() {
            if (streaming && ws != null && ws.isConnected()) {
                try {
                    JSONObject ping = new JSONObject();
                    ping.put("type", "ping");
                    ping.put("client_ts_ms", System.currentTimeMillis());
                    ws.sendText(ping.toString());
                } catch (Exception ignored) {}
                mainHandler.postDelayed(this, 2000L);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("phonecam_standalone", MODE_PRIVATE);
        loadPrefs();
        buildUi();

        camera = new Camera2Streamer(this, textureView, (bytes, w, h, ori, rear) -> {
            if (ws != null && ws.isConnected()) {
                byte flags = rear ? StreamProtocol.FLAG_REAR_CAMERA : 0;
                byte[] pkt = StreamProtocol.encode(
                        StreamProtocol.TYPE_VIDEO_JPEG,
                        videoSeq.getAndIncrement(),
                        System.currentTimeMillis(),
                        bytes,
                        flags,
                        w,
                        h,
                        ori
                );
                ws.sendBinary(pkt);
            }
            frameCount++;
            long now = System.currentTimeMillis();
            if (now - lastFpsTick >= 1000L) {
                double fps = frameCount * 1000.0 / (now - lastFpsTick);
                frameCount = 0;
                lastFpsTick = now;
                mainHandler.post(() -> statsPill.setText(String.format("%.1f fps · %d ms", fps, lastRttMs)));
            }
        });

        mic = new MicPcmStreamer(16000, (pcm, sr, samples) -> {
            if (ws != null && ws.isConnected()) {
                byte[] pkt = StreamProtocol.encode(
                        StreamProtocol.TYPE_AUDIO_PCM16,
                        audioSeq.getAndIncrement(),
                        System.currentTimeMillis(),
                        pcm,
                        (byte) 0,
                        sr,
                        1,
                        samples
                );
                ws.sendBinary(pkt);
            }
        });

        ensurePermissions();
    }

    private void loadPrefs() {
        deviceId = prefs.getString("device_id", null);
        if (deviceId == null) {
            deviceId = "android-" + UUID.randomUUID().toString().substring(0, 8);
            prefs.edit().putString("device_id", deviceId).apply();
        }
        transport = prefs.getString("transport", "usb");
        host = prefs.getString("host", "192.168.1.10");
        port = prefs.getInt("port", 8765);
        String defaultName = Build.MANUFACTURER + " " + Build.MODEL;
        deviceName = prefs.getString("device_name", defaultName);
        token = prefs.getString("token", "");
        trustLocalCert = prefs.getBoolean("trust_local_cert", true);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable pillBg(int fill, int stroke) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fill);
        gd.setCornerRadius(dp(999));
        if (stroke != 0) gd.setStroke(dp(1), stroke);
        return gd;
    }

    private Button makeDockButton(String label, int bg, int fg, int stroke) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setTextSize(13f);
        b.setBackground(pillBg(bg, stroke));
        b.setPadding(dp(14), dp(8), dp(14), dp(8));
        return b;
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        textureView = new TextureView(this);
        root.addView(textureView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Top HUD
        LinearLayout topHud = new LinearLayout(this);
        topHud.setOrientation(LinearLayout.HORIZONTAL);
        topHud.setGravity(Gravity.CENTER_VERTICAL);
        topHud.setPadding(dp(14), dp(16), dp(14), dp(14));
        topHud.setBackgroundColor(0xAA0A0D12);

        statusPill = new TextView(this);
        statusPill.setText("Ready · " + transport.toUpperCase());
        statusPill.setTextColor(0xFFEEF2F7);
        statusPill.setTextSize(13f);
        statusPill.setTypeface(null, Typeface.BOLD);
        statusPill.setBackground(pillBg(0xFF11161F, 0xFF283244));
        statusPill.setPadding(dp(12), dp(6), dp(12), dp(6));
        topHud.addView(statusPill);

        View spacer = new View(this);
        topHud.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        statsPill = new TextView(this);
        statsPill.setText("0.0 fps · 0 ms");
        statsPill.setTextColor(0xFFCBD5E1);
        statsPill.setTypeface(Typeface.MONOSPACE);
        statsPill.setTextSize(12f);
        statsPill.setPadding(0, 0, dp(10), 0);
        topHud.addView(statsPill);

        Button btnSetup = makeDockButton("Setup", 0xFF18202D, 0xFFEEF2F7, 0xFF334155);
        btnSetup.setOnClickListener(v -> showSettingsDialog());
        topHud.addView(btnSetup);

        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        root.addView(topHud, topLp);

        // Bottom dock
        LinearLayout dock = new LinearLayout(this);
        dock.setOrientation(LinearLayout.HORIZONTAL);
        dock.setGravity(Gravity.CENTER);
        dock.setPadding(dp(10), dp(16), dp(10), dp(22));
        dock.setBackgroundColor(0xC00A0D12);

        Button btnFlip = makeDockButton("Flip", 0xFF18202D, 0xFFEEF2F7, 0xFF334155);
        btnFlip.setOnClickListener(v -> camera.flipCamera());

        btnTorch = makeDockButton("Flash", 0xFF18202D, 0xFFEEF2F7, 0xFF334155);
        btnTorch.setOnClickListener(v -> {
            torchOn = !torchOn;
            camera.setTorch(torchOn);
            btnTorch.setText(torchOn ? "Flash On" : "Flash");
        });

        btnStream = makeDockButton("Start", 0xFF38BDF8, 0xFF061826, 0xFFF8FAFC);
        btnStream.setTypeface(null, Typeface.BOLD);
        btnStream.setPadding(dp(22), dp(14), dp(22), dp(14));
        btnStream.setOnClickListener(v -> {
            if (streaming) stopStreaming("Ready · " + transport.toUpperCase());
            else startStreaming();
        });

        btnMic = makeDockButton("Mic", 0xFF18202D, 0xFFEEF2F7, 0xFF334155);
        btnMic.setOnClickListener(v -> {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_PERMS);
                return;
            }
            micOn = !micOn;
            syncMic();
        });

        Button btnDim = makeDockButton("Dim", 0xFF18202D, 0xFFEEF2F7, 0xFF334155);
        btnDim.setOnClickListener(v -> dimOverlay.setVisibility(View.VISIBLE));

        int gap = dp(6);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.setMargins(gap, 0, gap, 0);
        dock.addView(btnFlip, bLp);
        dock.addView(btnTorch, bLp);
        dock.addView(btnStream, bLp);
        dock.addView(btnMic, bLp);
        dock.addView(btnDim, bLp);

        FrameLayout.LayoutParams botLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        root.addView(dock, botLp);

        // OLED Saver overlay
        dimOverlay = new FrameLayout(this);
        dimOverlay.setBackgroundColor(Color.BLACK);
        dimOverlay.setVisibility(View.GONE);
        TextView wakeText = new TextView(this);
        wakeText.setText("OLED saver mode · Tap to wake viewfinder");
        wakeText.setTextColor(0xFF64748B);
        wakeText.setTextSize(14f);
        dimOverlay.addView(wakeText, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        dimOverlay.setOnClickListener(v -> dimOverlay.setVisibility(View.GONE));
        root.addView(dimOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
    }

    private void ensurePermissions() {
        List<String> needed = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA);
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (needed.isEmpty()) {
            camera.start();
        } else {
            requestPermissions(needed.toArray(new String[0]), REQ_PERMS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int reqCode, String[] perms, int[] results) {
        super.onRequestPermissionsResult(reqCode, perms, results);
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            camera.start();
        } else {
            Toast.makeText(this, "Camera permission is required", Toast.LENGTH_LONG).show();
        }
    }

    private void syncMic() {
        boolean hasPerm = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        if (micOn && streaming && hasPerm) {
            mic.start();
            btnMic.setText("Mic On");
        } else {
            mic.stop();
            btnMic.setText("Mic");
        }
    }

    private String buildWsUrl() {
        String scheme = "usb".equals(transport) ? "ws" : "wss";
        String h = "usb".equals(transport) ? "127.0.0.1" : (host.isEmpty() ? "192.168.1.10" : host);
        String q = "transport=" + transport;
        if (!token.isEmpty()) {
            try { q += "&token=" + URLEncoder.encode(token, "UTF-8"); } catch (Exception ignored) {}
        }
        return scheme + "://" + h + ":" + port + "/ws/phone?" + q;
    }

    private void startStreaming() {
        streaming = true;
        btnStream.setText("Stop");
        btnStream.setBackground(pillBg(0xFFEF4444, 0xFFFECACA));
        btnStream.setTextColor(Color.WHITE);
        statusPill.setText("Connecting (" + transport.toUpperCase() + ")…");
        camera.setStreaming(true);

        Intent svc = new Intent(this, StreamForegroundService.class);
        boolean includeMic = micOn && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        svc.putExtra(StreamForegroundService.EXTRA_INCLUDE_MIC, includeMic);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc);
        else startService(svc);

        ws = new SimpleWebSocket(buildWsUrl(), trustLocalCert, new SimpleWebSocket.Listener() {
            @Override
            public void onOpen() {
                try {
                    JSONObject hello = new JSONObject();
                    hello.put("type", "hello");
                    hello.put("device_id", deviceId);
                    hello.put("name", deviceName);
                    hello.put("platform", "android-native-sdk");
                    hello.put("transport", transport);
                    hello.put("app_version", "1.0.0");
                    JSONObject caps = new JSONObject();
                    caps.put("torch", true);
                    caps.put("zoom", true);
                    caps.put("exposure", true);
                    caps.put("focus", true);
                    caps.put("mic", true);
                    hello.put("capabilities", caps);
                    ws.sendText(hello.toString());
                } catch (Exception ignored) {}
                mainHandler.post(() -> {
                    statusPill.setText("Live · " + transport.toUpperCase());
                    syncMic();
                    mainHandler.postDelayed(pingTask, 1500L);
                });
            }

            @Override
            public void onText(String text) {
                handleServerMessage(text);
            }

            @Override
            public void onClose(String reason) {
                mainHandler.post(() -> {
                    if (streaming) stopStreaming("Offline: " + reason);
                });
            }
        });
        ws.connectAsync();
    }

    private void handleServerMessage(String text) {
        try {
            JSONObject obj = new JSONObject(text);
            String type = obj.optString("type");
            if ("welcome".equals(type)) {
                JSONObject s = obj.optJSONObject("settings");
                if (s != null) mainHandler.post(() -> applySettings(s));
            } else if ("settings".equals(type)) {
                mainHandler.post(() -> applySettings(obj));
            } else if ("focus".equals(type)) {
                float x = (float) obj.optDouble("x", 0.5);
                float y = (float) obj.optDouble("y", 0.5);
                mainHandler.post(() -> camera.triggerFocus(x, y));
            } else if ("ping".equals(type)) {
                JSONObject pong = new JSONObject();
                pong.put("type", "pong");
                pong.put("server_ts_ms", obj.optLong("server_ts_ms", 0L));
                if (ws != null) ws.sendText(pong.toString());
            } else if ("pong".equals(type)) {
                long sent = obj.optLong("client_ts_ms", 0L);
                if (sent > 0L) lastRttMs = Math.max(0L, System.currentTimeMillis() - sent);
            }
        } catch (Exception ignored) {}
    }

    private void applySettings(JSONObject s) {
        if (s.has("resolution")) camera.setResolutionPreset(s.optString("resolution"));
        if (s.has("fps")) camera.setFps(s.optInt("fps", 30));
        if (s.has("quality")) camera.setQuality(s.optInt("quality", 80));
        if (s.has("facing")) camera.setFacing(!"user".equals(s.optString("facing")));
        if (s.has("zoom")) camera.setZoom((float) s.optDouble("zoom", 1.0));
        if (s.has("exposure")) camera.setExposureEv((float) s.optDouble("exposure", 0.0));
        if (s.has("torch")) {
            torchOn = s.optBoolean("torch", false);
            camera.setTorch(torchOn);
            btnTorch.setText(torchOn ? "Flash On" : "Flash");
        }
        if (s.has("mic_enabled")) {
            micOn = s.optBoolean("mic_enabled", false);
            syncMic();
        }
    }

    private void stopStreaming(String status) {
        streaming = false;
        mainHandler.removeCallbacks(pingTask);
        camera.setStreaming(false);
        mic.stop();
        if (ws != null) {
            SimpleWebSocket old = ws;
            ws = null;
            old.close();
        }
        stopService(new Intent(this, StreamForegroundService.class));
        btnStream.setText("Start");
        btnStream.setBackground(pillBg(0xFF38BDF8, 0xFFF8FAFC));
        btnStream.setTextColor(0xFF061826);
        btnMic.setText("Mic");
        statusPill.setText(status);
    }

    private void showSettingsDialog() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(14), dp(20), dp(10));

        RadioGroup rg = new RadioGroup(this);
        rg.setOrientation(LinearLayout.HORIZONTAL);
        RadioButton rbUsb = new RadioButton(this);
        rbUsb.setText("USB (ADB)");
        RadioButton rbWifi = new RadioButton(this);
        rbWifi.setText("Wi-Fi (WSS)");
        rg.addView(rbUsb);
        rg.addView(rbWifi);
        if ("usb".equals(transport)) rbUsb.setChecked(true); else rbWifi.setChecked(true);
        form.addView(rg);

        EditText etHost = new EditText(this);
        etHost.setHint("Desktop LAN IP (e.g. 192.168.1.10)");
        etHost.setText(host);
        form.addView(etHost);

        EditText etPort = new EditText(this);
        etPort.setHint("Port (8765 USB / 8766 Wi-Fi)");
        etPort.setText(String.valueOf(port));
        form.addView(etPort);

        EditText etToken = new EditText(this);
        etToken.setHint("Pairing token (Wi-Fi)");
        etToken.setText(token);
        form.addView(etToken);

        EditText etName = new EditText(this);
        etName.setHint("Device name");
        etName.setText(deviceName);
        form.addView(etName);

        CheckBox cbTrust = new CheckBox(this);
        cbTrust.setText("Trust local self-signed LAN certificate");
        cbTrust.setChecked(trustLocalCert);
        form.addView(cbTrust);

        rg.setOnCheckedChangeListener((g, id) -> etPort.setText(id == rbUsb.getId() ? "8765" : "8766"));
        scroll.addView(form);

        new AlertDialog.Builder(this)
                .setTitle("Connection Setup")
                .setView(scroll)
                .setPositiveButton("Save", (d, w) -> {
                    transport = rbUsb.isChecked() ? "usb" : "wifi";
                    host = etHost.getText().toString().trim();
                    try { port = Integer.parseInt(etPort.getText().toString().trim()); }
                    catch (NumberFormatException e) { port = "usb".equals(transport) ? 8765 : 8766; }
                    token = etToken.getText().toString().trim();
                    deviceName = etName.getText().toString().trim();
                    if (deviceName.isEmpty()) deviceName = Build.MODEL;
                    trustLocalCert = cbTrust.isChecked();
                    prefs.edit()
                            .putString("transport", transport)
                            .putString("host", host)
                            .putInt("port", port)
                            .putString("token", token)
                            .putString("device_name", deviceName)
                            .putBoolean("trust_local_cert", trustLocalCert)
                            .apply();
                    statusPill.setText("Ready · " + transport.toUpperCase());
                    Toast.makeText(this, "Saved " + transport.toUpperCase() + " settings", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    @Override
    protected void onDestroy() {
        stopStreaming("Stopped");
        camera.release();
        super.onDestroy();
    }
}
