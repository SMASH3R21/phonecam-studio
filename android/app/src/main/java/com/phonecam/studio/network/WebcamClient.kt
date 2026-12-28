package com.phonecam.studio.network

import android.annotation.SuppressLint
import com.phonecam.studio.protocol.StreamProtocol
import com.phonecam.studio.ui.ConnectionConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class WebcamClient(
    private val config: ConnectionConfig,
    private val onConnected: () -> Unit,
    private val onDisconnected: (reason: String) -> Unit,
    private val onSettings: (JSONObject) -> Unit,
    private val onFocus: (x: Float, y: Float) -> Unit,
    private val onLatencyMs: (Long) -> Unit,
) {
    private val client: OkHttpClient = buildHttpClient(config.trustLocalCert)
    private var ws: WebSocket? = null
    private val videoSeq = AtomicInteger(0)
    private val audioSeq = AtomicInteger(0)

    @Volatile var isConnected: Boolean = false
        private set

    fun connect() {
        val req = Request.Builder().url(config.buildWebSocketUrl()).build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                isConnected = true
                val hello = JSONObject().apply {
                    put("type", "hello")
                    put("device_id", config.deviceId)
                    put("name", config.deviceName)
                    put("platform", "android-native")
                    put("transport", config.transport)
                    put("app_version", "1.0.0")
                    put("capabilities", JSONObject().apply {
                        put("torch", true)
                        put("zoom", true)
                        put("exposure", true)
                        put("focus", true)
                        put("mic", true)
                    })
                }
                webSocket.send(hello.toString())
                onConnected()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val obj = JSONObject(text)
                    when (obj.optString("type")) {
                        "welcome" -> obj.optJSONObject("settings")?.let(onSettings)
                        "settings" -> onSettings(obj)
                        "focus" -> onFocus(
                            obj.optDouble("x", 0.5).toFloat(),
                            obj.optDouble("y", 0.5).toFloat(),
                        )
                        "ping" -> {
                            val pong = JSONObject().apply {
                                put("type", "pong")
                                put("server_ts_ms", obj.optLong("server_ts_ms", 0L))
                            }
                            webSocket.send(pong.toString())
                        }
                        "pong" -> {
                            val sent = obj.optLong("client_ts_ms", 0L)
                            if (sent > 0L) {
                                onLatencyMs((System.currentTimeMillis() - sent).coerceAtLeast(0L))
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                isConnected = false
                webSocket.close(1000, null)
                onDisconnected(reason.ifBlank { "Closed ($code)" })
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                isConnected = false
                onDisconnected(t.message ?: "Connection failed")
            }
        })
    }

    fun sendVideoFrame(jpegBytes: ByteArray, width: Int, height: Int, rotationDeg: Int, rear: Boolean) {
        val socket = ws ?: return
        if (!isConnected || socket.queueSize() > 512_000L) return
        val flags: Byte = if (rear) StreamProtocol.FLAG_REAR_CAMERA else 0
        val packet = StreamProtocol.encode(
            msgType = StreamProtocol.TYPE_VIDEO_JPEG,
            seq = videoSeq.getAndIncrement(),
            timestampMs = System.currentTimeMillis(),
            payload = jpegBytes,
            flags = flags,
            param1 = width,
            param2 = height,
            param3 = rotationDeg,
        )
        socket.send(packet.toByteString())
    }

    fun sendAudioChunk(pcm16Le: ByteArray, sampleRateHz: Int, sampleCount: Int) {
        val socket = ws ?: return
        if (!isConnected || socket.queueSize() > 256_000L) return
        val packet = StreamProtocol.encode(
            msgType = StreamProtocol.TYPE_AUDIO_PCM16,
            seq = audioSeq.getAndIncrement(),
            timestampMs = System.currentTimeMillis(),
            payload = pcm16Le,
            param1 = sampleRateHz,
            param2 = 1,
            param3 = sampleCount,
        )
        socket.send(packet.toByteString())
    }

    fun sendPing() {
        val socket = ws ?: return
        if (!isConnected) return
        val ping = JSONObject().apply {
            put("type", "ping")
            put("client_ts_ms", System.currentTimeMillis())
        }
        socket.send(ping.toString())
    }

    fun close() {
        isConnected = false
        ws?.close(1000, "Client stopped")
        ws = null
    }

    companion object {
        @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
        private fun buildHttpClient(trustSelfSignedLan: Boolean): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(15, TimeUnit.SECONDS)
            if (trustSelfSignedLan) {
                val tm = object : X509TrustManager {
                    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                }
                val ctx = SSLContext.getInstance("TLS")
                ctx.init(null, arrayOf<TrustManager>(tm), SecureRandom())
                builder.sslSocketFactory(ctx.socketFactory, tm)
                builder.hostnameVerifier { _, _ -> true }
            }
            return builder.build()
        }
    }
}
