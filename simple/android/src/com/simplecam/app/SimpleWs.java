package com.simplecam.app;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Simple plain-LAN RFC 6455 WebSocket client (zero SSL cert warnings, zero external deps).
 */
public class SimpleWs {
    public interface Listener {
        void onOpen();
        void onText(String text);
        void onClose(String reason);
    }

    private final String host;
    private final int port;
    private final Listener listener;
    private final SecureRandom rng = new SecureRandom();
    private final AtomicBoolean open = new AtomicBoolean(false);
    private final Object lock = new Object();
    private Socket socket;
    private OutputStream out;

    public SimpleWs(String host, int port, Listener listener) {
        this.host = host;
        this.port = port;
        this.listener = listener;
    }

    public boolean isOpen() {
        return open.get();
    }

    public void connect() {
        new Thread(() -> {
            try {
                Socket s = new Socket();
                s.connect(new InetSocketAddress(host, port), 3500);
                s.setTcpNoDelay(true);
                socket = s;
                out = s.getOutputStream();
                DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 16384));

                byte[] k = new byte[16];
                rng.nextBytes(k);
                String req = "GET /ws HTTP/1.1\r\n"
                        + "Host: " + host + ":" + port + "\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Connection: Upgrade\r\n"
                        + "Sec-WebSocket-Key: " + Base64.getEncoder().encodeToString(k) + "\r\n"
                        + "Sec-WebSocket-Version: 13\r\n\r\n";
                out.write(req.getBytes(StandardCharsets.US_ASCII));
                out.flush();

                String line = readLine(in);
                if (line == null || !line.contains("101")) {
                    throw new IOException("PC did not accept webcam link");
                }
                while ((line = readLine(in)) != null && !line.isEmpty()) {}

                open.set(true);
                listener.onOpen();
                readLoop(in);
            } catch (Exception e) {
                finish(e.getMessage() != null ? e.getMessage() : "Could not reach PC");
            }
        }, "simplecam-ws").start();
    }

    private String readLine(DataInputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') bos.write(b);
        }
        return (b == -1 && bos.size() == 0) ? null : bos.toString("US-ASCII");
    }

    private void readLoop(DataInputStream in) {
        try {
            while (open.get()) {
                int b0 = in.readUnsignedByte();
                int b1 = in.readUnsignedByte();
                int op = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) len = in.readUnsignedShort();
                else if (len == 127) len = in.readLong();
                if (len < 0 || len > 8 * 1024 * 1024) throw new IOException("Bad frame");
                byte[] mk = null;
                if (masked) {
                    mk = new byte[4];
                    in.readFully(mk);
                }
                byte[] data = new byte[(int) len];
                in.readFully(data);
                if (masked && mk != null) {
                    for (int i = 0; i < data.length; i++) data[i] ^= mk[i & 3];
                }
                if (op == 1) listener.onText(new String(data, StandardCharsets.UTF_8));
                else if (op == 8) { finish("Closed by PC"); return; }
                else if (op == 9) sendFrame(10, data);
            }
        } catch (Exception e) {
            if (open.get()) finish("Lost connection to PC");
        }
    }

    public void sendText(String s) {
        sendFrame(1, s.getBytes(StandardCharsets.UTF_8));
    }

    public void sendBinary(byte[] jpeg) {
        sendFrame(2, jpeg);
    }

    private void sendFrame(int op, byte[] data) {
        if (!open.get() || out == null) return;
        byte[] mask = new byte[4];
        rng.nextBytes(mask);
        int len = data.length;
        ByteArrayOutputStream hdr = new ByteArrayOutputStream(14);
        hdr.write(0x80 | op);
        if (len <= 125) {
            hdr.write(0x80 | len);
        } else if (len <= 65535) {
            hdr.write(0x80 | 126);
            hdr.write((len >>> 8) & 0xFF);
            hdr.write(len & 0xFF);
        } else {
            hdr.write(0x80 | 127);
            long ll = len;
            for (int i = 7; i >= 0; i--) hdr.write((int) ((ll >>> (8 * i)) & 0xFF));
        }
        hdr.write(mask, 0, 4);
        byte[] masked = new byte[len];
        for (int i = 0; i < len; i++) masked[i] = (byte) (data[i] ^ mask[i & 3]);

        synchronized (lock) {
            try {
                out.write(hdr.toByteArray());
                out.write(masked);
                out.flush();
            } catch (IOException e) {
                finish("Lost connection to PC");
            }
        }
    }

    public void close() {
        if (open.get()) {
            try { sendFrame(8, new byte[0]); } catch (Exception ignored) {}
        }
        finish("Stopped");
    }

    private void finish(String reason) {
        boolean was = open.getAndSet(false);
        try { if (socket != null) socket.close(); } catch (IOException ignored) {}
        socket = null;
        out = null;
        if (was || reason != null) listener.onClose(reason);
    }
}
