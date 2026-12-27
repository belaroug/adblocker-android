package com.adblocker.app;

import android.net.VpnService;
import android.util.Log;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * وسيط UDP للحزم غير الموجهة إلى المنفذ 53 عند تفعيل addRoute("0.0.0.0", 0).
 */
public class UdpPacketProxy implements Runnable {

    private static final String TAG = "UdpPacketProxy";
    private static final int MAX_SESSIONS = 128;
    private static final long IDLE_TIMEOUT_MS = 30_000L;

    private static final class UdpSession {
        final String key;
        final byte[] clientIp;
        final byte[] serverIp;
        final int clientPort;
        final int serverPort;
        final DatagramChannel channel;
        long lastActivityMs;

        UdpSession(String key, byte[] clientIp, byte[] serverIp,
                   int clientPort, int serverPort, DatagramChannel channel) {
            this.key = key;
            this.clientIp = clientIp;
            this.serverIp = serverIp;
            this.clientPort = clientPort;
            this.serverPort = serverPort;
            this.channel = channel;
            this.lastActivityMs = System.currentTimeMillis();
        }
    }

    private final VpnService vpnService;
    private final TcpPacketProxy.TunWriter tunWriter;
    private final ConcurrentHashMap<String, UdpSession> sessions = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Runnable> pendingTasks = new ConcurrentLinkedQueue<>();

    private Selector selector;
    private Thread workerThread;
    private volatile boolean running;

    public UdpPacketProxy(VpnService vpnService, TcpPacketProxy.TunWriter tunWriter) {
        this.vpnService = vpnService;
        this.tunWriter = tunWriter;
    }

    public void start() throws IOException {
        selector = Selector.open();
        running = true;
        workerThread = new Thread(this, "AdBlock-UdpProxy");
        workerThread.start();
    }

    public void stop() {
        running = false;
        if (selector != null) selector.wakeup();
        if (workerThread != null) {
            try {
                workerThread.join(1000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        for (UdpSession s : sessions.values()) {
            closeQuietly(s);
        }
        sessions.clear();
        if (selector != null) {
            try {
                selector.close();
            } catch (IOException ignored) {
            }
        }
    }

    public void handlePacket(byte[] packet, int length) {
        if (!running || length < 28) return;
        int ipLen = (packet[0] & 0x0F) * 4;
        int totalLen = Math.min(DnsPacketParser.readUint16(packet, 2), length);
        if (totalLen < ipLen + 8) return;

        int srcPort = DnsPacketParser.readUint16(packet, ipLen);
        int dstPort = DnsPacketParser.readUint16(packet, ipLen + 2);
        int udpLen = DnsPacketParser.readUint16(packet, ipLen + 4);
        int payloadOffset = ipLen + 8;
        int payloadLen = Math.min(udpLen - 8, totalLen - payloadOffset);
        if (payloadLen <= 0) return;

        byte[] clientIp = new byte[]{packet[12], packet[13], packet[14], packet[15]};
        byte[] serverIp = new byte[]{packet[16], packet[17], packet[18], packet[19]};
        byte[] payload = new byte[payloadLen];
        System.arraycopy(packet, payloadOffset, payload, 0, payloadLen);

        String key = DnsPacketParser.ipToString(clientIp, 0) + ":" + srcPort
                + "->" + DnsPacketParser.ipToString(serverIp, 0) + ":" + dstPort;

        pendingTasks.add(() -> forwardUdp(key, clientIp, srcPort, serverIp, dstPort, payload));
        if (selector != null) selector.wakeup();
    }

    private void forwardUdp(String key, byte[] clientIp, int clientPort,
                            byte[] serverIp, int serverPort, byte[] payload) {
        try {
            UdpSession session = sessions.get(key);
            if (session == null) {
                if (sessions.size() >= MAX_SESSIONS) {
                    cleanupIdle(System.currentTimeMillis());
                }
                DatagramChannel ch = DatagramChannel.open();
                if (!vpnService.protect(ch.socket())) {
                    ch.close();
                    return;
                }
                ch.configureBlocking(false);
                ch.connect(new InetSocketAddress(InetAddress.getByAddress(serverIp), serverPort));
                session = new UdpSession(key, clientIp, serverIp, clientPort, serverPort, ch);
                ch.register(selector, SelectionKey.OP_READ, session);
                sessions.put(key, session);
            }
            session.lastActivityMs = System.currentTimeMillis();
            session.channel.write(ByteBuffer.wrap(payload));
        } catch (IOException e) {
            Log.d(TAG, "تعذر تمرير UDP: " + e.getMessage());
        }
    }

    @Override
    public void run() {
        ByteBuffer buf = ByteBuffer.allocate(2048);
        long lastClean = System.currentTimeMillis();

        while (running) {
            try {
                Runnable task;
                while ((task = pendingTasks.poll()) != null) {
                    task.run();
                }

                selector.select(500);

                while ((task = pendingTasks.poll()) != null) {
                    task.run();
                }

                Iterator<SelectionKey> it = selector.selectedKeys().iterator();
                while (it.hasNext()) {
                    SelectionKey key = it.next();
                    it.remove();
                    if (!key.isValid() || !key.isReadable()) continue;

                    UdpSession s = (UdpSession) key.attachment();
                    try {
                        buf.clear();
                        int n = s.channel.read(buf);
                        if (n > 0) {
                            s.lastActivityMs = System.currentTimeMillis();
                            byte[] resp = DnsPacketParser.wrapUdpResponse(
                                    s.serverIp, s.serverPort, s.clientIp, s.clientPort, buf.array(), n);
                            tunWriter.writePacket(resp);
                        }
                    } catch (IOException e) {
                        sessions.remove(s.key);
                        closeQuietly(s);
                    }
                }

                long now = System.currentTimeMillis();
                if (now - lastClean > 15_000L) {
                    cleanupIdle(now);
                    lastClean = now;
                }
            } catch (IOException e) {
                if (running) Log.w(TAG, "خطأ في Selector UDP: " + e.getMessage());
            }
        }
    }

    private void cleanupIdle(long now) {
        for (Map.Entry<String, UdpSession> entry : sessions.entrySet()) {
            if (now - entry.getValue().lastActivityMs > IDLE_TIMEOUT_MS) {
                sessions.remove(entry.getKey());
                closeQuietly(entry.getValue());
            }
        }
    }

    private void closeQuietly(UdpSession s) {
        try {
            s.channel.close();
        } catch (IOException ignored) {
        }
    }
}
