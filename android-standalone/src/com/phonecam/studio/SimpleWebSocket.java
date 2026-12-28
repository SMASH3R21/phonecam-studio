package com.phonecam.studio;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Minimal pure-Java RFC 6455 WebSocket client supporting ws:// (USB) and wss:// (Wi-Fi LAN).
 */
public class SimpleWebSocket {
    public interface Listener {
        void onOpen();
        void onText(String text);
        void onClose(String reason);
    }

    private final URI uri;
    private final boolean trustLocalCert;
    private final Listener listener;
    private final SecureRandom rng = new SecureRandom();
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final Object writeLock = new Object();

    private Socket socket;
    private OutputStream out;
    private Thread readerThread;

    public SimpleWebSocket(String url, boolean trustLocalCert, Listener listener) {
        this.uri = URI.create(url);
        this.trustLocalCert = trustLocalCert;
        this.listener = listener;
    }

    public boolean isConnected() {
        return connected.get();
    }

    public void connectAsync() {
        new Thread(this::connectBlocking, "phonecam-ws-connect").start();
    }

    private void connectBlocking() {
        try {
            String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase() : "ws";
            String host = uri.getHost();
            int port = uri.getPort();
            boolean useTls = "wss".equals(scheme);
            if (port < 0) port = useTls ? 443 : 80;
            String path = (uri.getRawPath() == null || uri.getRawPath().isEmpty()) ? "/" : uri.getRawPath();
            if (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) {
                path += "?" + uri.getRawQuery();
            }

            if (useTls) {
                SSLContext ctx = SSLContext.getInstance("TLS");
                if (trustLocalCert) {
                    TrustManager[] tms = new TrustManager[]{new X509TrustManager() {
                        @Override public void checkClientTrusted(X509Certificate[] c, String a) {}
                        @Override public void checkServerTrusted(X509Certificate[] c, String a) {}
                        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                    }};
                    ctx.init(null, tms, rng);
                } else {
                    ctx.init(null, null, rng);
                }
                Socket raw = new Socket();
                raw.connect(new InetSocketAddress(host, port), 6000);
                raw.setTcpNoDelay(true);
                SSLSocket ssl = (SSLSocket) ctx.getSocketFactory().createSocket(raw, host, port, true);
                ssl.startHandshake();
                socket = ssl;
            } else {
                Socket raw = new Socket();
                raw.connect(new InetSocketAddress(host, port), 6000);
                raw.setTcpNoDelay(true);
                socket = raw;
            }

            out = socket.getOutputStream();
            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 16384));

            byte[] keyBytes = new byte[16];
            rng.nextBytes(keyBytes);
            String wsKey = Base64.getEncoder().encodeToString(keyBytes);

            String req = "GET " + path + " HTTP/1.1\r\n"
                    + "Host: " + host + ":" + port + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n";
            out.write(req.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            String statusLine = readAsciiLine(in);
            if (statusLine == null || !statusLine.contains("101")) {
                throw new IOException("Handshake rejected: " + statusLine);
            }
            String line;
            while ((line = readAsciiLine(in)) != null && !line.isEmpty()) {
                // drain headers
            }

            connected.set(true);
            listener.onOpen();

            readerThread = new Thread(() -> readLoop(in), "phonecam-ws-read");
            readerThread.start();
        } catch (Exception e) {
            closeInternal(e.getMessage() != null ? e.getMessage() : "Connection failed");
        }
    }

    private String readAsciiLine(DataInputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') bos.write(b);
        }
        if (b == -1 && bos.size() == 0) return null;
        return bos.toString("US-ASCII");
    }

    private void readLoop(DataInputStream in) {
        try {
            while (connected.get()) {
                int b0 = in.readUnsignedByte();
                int b1 = in.readUnsignedByte();
                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) {
                    len = in.readUnsignedShort();
                } else if (len == 127) {
                    len = in.readLong();
                }
                if (len < 0 || len > 16 * 1024 * 1024) {
                    throw new IOException("Invalid frame length: " + len);
                }
                byte[] maskKey = null;
                if (masked) {
                    maskKey = new byte[4];
                    in.readFully(maskKey);
                }
                byte[] payload = new byte[(int) len];
                in.readFully(payload);
                if (masked && maskKey != null) {
                    for (int i = 0; i < payload.length; i++) {
                        payload[i] ^= maskKey[i & 3];
                    }
                }
                if (opcode == 0x1) { // Text
                    listener.onText(new String(payload, StandardCharsets.UTF_8));
                } else if (opcode == 0x8) { // Close
                    closeInternal("Server closed");
                    return;
                } else if (opcode == 0x9) { // Ping -> Pong
                    sendFrame(0xA, payload);
                }
            }
        } catch (Exception e) {
            if (connected.get()) {
                closeInternal(e.getMessage() != null ? e.getMessage() : "Disconnected");
            }
        }
    }

    public void sendText(String text) {
        sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    public void sendBinary(byte[] data) {
        sendFrame(0x2, data);
    }

    private void sendFrame(int opcode, byte[] payload) {
        if (!connected.get() || out == null) return;
        byte[] mask = new byte[4];
        rng.nextBytes(mask);
        int len = payload.length;

        ByteArrayOutputStream header = new ByteArrayOutputStream(14);
        header.write(0x80 | (opcode & 0x0F));
        if (len <= 125) {
            header.write(0x80 | len);
        } else if (len <= 65535) {
            header.write(0x80 | 126);
            header.write((len >>> 8) & 0xFF);
            header.write(len & 0xFF);
        } else {
            header.write(0x80 | 127);
            long ll = len;
            for (int i = 7; i >= 0; i--) {
                header.write((int) ((ll >>> (8 * i)) & 0xFF));
            }
        }
        header.write(mask, 0, 4);

        byte[] masked = new byte[len];
        for (int i = 0; i < len; i++) {
            masked[i] = (byte) (payload[i] ^ mask[i & 3]);
        }

        synchronized (writeLock) {
            try {
                out.write(header.toByteArray());
                out.write(masked);
                out.flush();
            } catch (IOException e) {
                closeInternal(e.getMessage() != null ? e.getMessage() : "Send failed");
            }
        }
    }

    public void close() {
        if (connected.get()) {
            try { sendFrame(0x8, new byte[0]); } catch (Exception ignored) {}
        }
        closeInternal("Closed");
    }

    private void closeInternal(String reason) {
        boolean wasOpen = connected.getAndSet(false);
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {}
        socket = null;
        out = null;
        if (wasOpen || reason != null) {
            listener.onClose(reason);
        }
    }
}
