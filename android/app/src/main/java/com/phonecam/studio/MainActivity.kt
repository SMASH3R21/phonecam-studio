package com.phonecam.studio

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.phonecam.studio.audio.MicStreamer
import com.phonecam.studio.camera.CameraStreamer
import com.phonecam.studio.databinding.ActivityMainBinding
import com.phonecam.studio.databinding.DialogSettingsBinding
import com.phonecam.studio.network.WebcamClient
import com.phonecam.studio.service.CameraForegroundService
import com.phonecam.studio.ui.ConnectionConfig
import com.phonecam.studio.ui.SettingsPrefs
import org.json.JSONObject

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: SettingsPrefs
    private lateinit var config: ConnectionConfig
    private lateinit var cameraStreamer: CameraStreamer
    private lateinit var micStreamer: MicStreamer
    private var client: WebcamClient? = null

    private var torchEnabled = false
    private var micEnabled = false
    private var isStreaming = false
    private var frameCounter = 0
    private var lastFpsTickMs = System.currentTimeMillis()
    private var lastLatencyMs = 0L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pingRunnable = object : Runnable {
        override fun run() {
            if (isStreaming) {
                client?.sendPing()
                mainHandler.postDelayed(this, 2000L)
            }
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result[Manifest.permission.CAMERA] == true) {
            cameraStreamer.start()
        } else {
            Toast.makeText(this, "Camera permission is required.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = SettingsPrefs(this)
        config = prefs.load()

        cameraStreamer = CameraStreamer(
            context = this,
            lifecycleOwner = this,
            previewView = binding.previewView,
            onJpegFrame = { bytes, w, h, rot, rear ->
                client?.sendVideoFrame(bytes, w, h, rot, rear)
                frameCounter++
                val now = System.currentTimeMillis()
                val elapsed = now - lastFpsTickMs
                if (elapsed >= 1000L) {
                    val fps = frameCounter * 1000.0 / elapsed
                    frameCounter = 0
                    lastFpsTickMs = now
                    mainHandler.post {
                        binding.statsPill.text = String.format("%.1f fps · %d ms", fps, lastLatencyMs)
                    }
                }
            },
        )

        micStreamer = MicStreamer { pcm, sr, count ->
            client?.sendAudioChunk(pcm, sr, count)
        }

        setupButtons()
        ensurePermissionsAndStartCamera()
    }

    private fun setupButtons() {
        binding.btnSettings.setOnClickListener { showSettingsDialog() }
        binding.btnFlip.setOnClickListener { cameraStreamer.flipCamera() }
        binding.btnTorch.setOnClickListener {
            torchEnabled = !torchEnabled
            cameraStreamer.setTorch(torchEnabled)
            binding.btnTorch.text = if (torchEnabled) "Flash On" else getString(R.string.btn_flash)
        }
        binding.btnMic.setOnClickListener {
            if (!hasMicPermission()) {
                permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                return@setOnClickListener
            }
            micEnabled = !micEnabled
            updateMicState()
        }
        binding.btnStream.setOnClickListener {
            if (isStreaming) stopStreaming() else startStreaming()
        }
        binding.btnDim.setOnClickListener { binding.dimOverlay.visibility = View.VISIBLE }
        binding.dimOverlay.setOnClickListener { binding.dimOverlay.visibility = View.GONE }
    }

    private fun ensurePermissionsAndStartCamera() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isEmpty()) {
            cameraStreamer.start()
        } else {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun updateMicState() {
        if (micEnabled && isStreaming && hasMicPermission()) {
            micStreamer.start()
            binding.btnMic.text = "Mic On"
        } else {
            micStreamer.stop()
            binding.btnMic.text = getString(R.string.btn_mic)
        }
    }

    private fun startStreaming() {
        isStreaming = true
        binding.btnStream.text = getString(R.string.btn_stop)
        binding.statusPill.text = "Connecting (${config.transport.uppercase()})…"
        cameraStreamer.streamingEnabled = true

        val svc = Intent(this, CameraForegroundService::class.java).apply {
            putExtra(CameraForegroundService.EXTRA_INCLUDE_MIC, hasMicPermission() && micEnabled)
        }
        ContextCompat.startForegroundService(this, svc)

        client = WebcamClient(
            config = config,
            onConnected = {
                mainHandler.post {
                    binding.statusPill.text = "Live · ${config.transport.uppercase()}"
                    updateMicState()
                    mainHandler.postDelayed(pingRunnable, 1500L)
                }
            },
            onDisconnected = { reason ->
                mainHandler.post {
                    if (isStreaming) {
                        stopStreaming("Offline: $reason")
                    }
                }
            },
            onSettings = { obj -> mainHandler.post { applyRemoteSettings(obj) } },
            onFocus = { x, y -> mainHandler.post { cameraStreamer.triggerFocus(x, y) } },
            onLatencyMs = { ms -> lastLatencyMs = ms },
        ).also { it.connect() }
    }

    private fun stopStreaming(statusText: String = getString(R.string.status_ready)) {
        isStreaming = false
        mainHandler.removeCallbacks(pingRunnable)
        cameraStreamer.streamingEnabled = false
        micStreamer.stop()
        client?.close()
        client = null
        stopService(Intent(this, CameraForegroundService::class.java))
        binding.btnStream.text = getString(R.string.btn_start)
        binding.statusPill.text = statusText
        binding.btnMic.text = getString(R.string.btn_mic)
    }

    private fun applyRemoteSettings(obj: JSONObject) {
        if (obj.has("resolution")) cameraStreamer.setPreset(obj.optString("resolution"))
        if (obj.has("fps")) cameraStreamer.targetFps = obj.optInt("fps", 30)
        if (obj.has("quality")) cameraStreamer.jpegQuality = obj.optInt("quality", 80)
        if (obj.has("facing")) cameraStreamer.setFacing(obj.optString("facing") != "user")
        if (obj.has("zoom")) cameraStreamer.setZoom(obj.optDouble("zoom", 1.0).toFloat())
        if (obj.has("exposure")) cameraStreamer.setExposureEv(obj.optDouble("exposure", 0.0).toFloat())
        if (obj.has("torch")) {
            torchEnabled = obj.optBoolean("torch", false)
            cameraStreamer.setTorch(torchEnabled)
            binding.btnTorch.text = if (torchEnabled) "Flash On" else getString(R.string.btn_flash)
        }
        if (obj.has("mic_enabled")) {
            micEnabled = obj.optBoolean("mic_enabled", false)
            updateMicState()
        }
    }

    private fun showSettingsDialog() {
        val dlgBinding = DialogSettingsBinding.inflate(layoutInflater)
        if (config.transport == "usb") dlgBinding.rbUsb.isChecked = true else dlgBinding.rbWifi.isChecked = true
        dlgBinding.etHost.setText(config.host)
        dlgBinding.etPort.setText(config.port.toString())
        dlgBinding.etToken.setText(config.token)
        dlgBinding.etName.setText(config.deviceName)
        dlgBinding.cbTrustLocalCert.isChecked = config.trustLocalCert

        dlgBinding.rgTransport.setOnCheckedChangeListener { _, checkedId ->
            if (checkedId == dlgBinding.rbUsb.id) {
                dlgBinding.etPort.setText("8765")
            } else {
                dlgBinding.etPort.setText("8766")
            }
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.btn_settings)
            .setView(dlgBinding.root)
            .setPositiveButton("Save") { _, _ ->
                val transport = if (dlgBinding.rbUsb.isChecked) "usb" else "wifi"
                val portVal = dlgBinding.etPort.text.toString().toIntOrNull()
                    ?: if (transport == "usb") 8765 else 8766
                config = config.copy(
                    transport = transport,
                    host = dlgBinding.etHost.text.toString().trim(),
                    port = portVal,
                    token = dlgBinding.etToken.text.toString().trim(),
                    deviceName = dlgBinding.etName.text.toString().trim().ifBlank { config.deviceName },
                    trustLocalCert = dlgBinding.cbTrustLocalCert.isChecked,
                )
                prefs.save(config)
                Toast.makeText(this, "Saved ${transport.uppercase()} settings", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onDestroy() {
        stopStreaming()
        cameraStreamer.release()
        super.onDestroy()
    }
}
