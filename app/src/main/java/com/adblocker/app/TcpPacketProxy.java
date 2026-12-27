package com.adblocker.app;

import android.net.VpnService;
import android.util.Log;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;

/**
 * وسيط TCP حقيقي بلغة Java باستخدام NIO Selector لتمرير الاتصالات عند addRoute("0.0.0.0", 0).
 */
public class TcpPacketProxy implements Runnable {

    private static final String TAG = "TcpPacketProxy";

    private static final int FLAG_FIN = 0x01;
    private static final int FLAG_SYN = 0x02;
    private static final int FLAG_RST = 0x04;
    private static final int FLAG_PSH = 0x08;
    private static final int FLAG_ACK = 0x10;

    private static final int MAX_TCP_PAYLOAD = 1360;
    private static final long IDLE_TIMEOUT_MS = 90_000L;
    private static final long CONNECT_TIMEOUT_MS = 15_000L;

    public interface TunWriter {
        void writePacket(byte[] packet);
    }

    private static final class ConnKey {
        final int srcIp, dstIp, srcPort, dstPort;

        ConnKey(int srcIp, int srcPort, int dstIp, int dstPort) {
            this.srcIp = srcIp;
            this.srcPort = srcPort;
            this.dstIp = dstIp;
            this.dstPort = dstPort;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ConnKey)) return false;
            ConnKey k = (ConnKey) o;
            return srcIp == k.srcIp && srcPort == k.srcPort
                    && dstIp == k.dstIp && dstPort == k.dstPort;
        }

        @Override
        public int hashCode() {
            int r = srcIp;
            r = 31 * r + srcPort;
            r = 31 * r + dstIp;
            r = 31 * r + dstPort;
            return r;
        }
    }

    private static final class TcpSession {
        final ConnKey key;
        final byte[] clientIp;
        final byte[] serverIp;
        SocketChannel channel;
        SelectionKey selectionKey;

        int serverSeq;
        int expectedClientSeq;
        boolean connected;
        boolean clientFinReceived;
        boolean serverFinSent;
        boolean closed;
        long lastActivityMs;

        final ArrayDeque<ByteBuffer> toServerQueue = new ArrayDeque<>();

        TcpSession(ConnKey key, byte[] clientIp, byte[] serverIp, int clientInitialSeq) {
            this.key = key;
            this.clientIp = clientIp;
            this.serverIp = serverIp;
            this.serverSeq = ThreadLocalRandom.current().nextInt();
            this.expectedClientSeq = clientInitialSeq + 1;
            this.lastActivityMs = System.currentTimeMillis();
        }
    }

    private final VpnService vpnService;
    private final TunWriter tunWriter;
    private final ConcurrentHashMap<ConnKey, TcpSession> sessions = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Runnable> pendingTasks = new ConcurrentLinkedQueue<>();

    private Selector selector;
    private Thread workerThread;
    private volatile boolean running;

    public TcpPacketProxy(VpnService vpnService, TunWriter tunWriter) {
        this.vpnService = vpnService;
        this.tunWriter = tunWriter;
    }

    public void start() throws IOException {
        selector = Selector.open();
        running = true;
        workerThread = new Thread(this, "AdBlock-TcpProxy");
        workerThread.start();
    }

    public void stop() {
        running = false;
        if (selector != null) {
            selector.wakeup();
        }
        if (workerThread != null) {
            try {
                workerThread.join(1500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        for (TcpSession session : sessions.values()) {
            closeSessionQuietly(session);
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
        if (!running || length < 40) return;

        int ipHeaderLen = (packet[0] & 0x0F) * 4;
        int totalLen = Math.min(DnsPacketParser.readUint16(packet, 2), length);
        if (totalLen < ipHeaderLen + 20) return;

        int tcpOffset = ipHeaderLen;
        int srcPort = DnsPacketParser.readUint16(packet, tcpOffset);
        int dstPort = DnsPacketParser.readUint16(packet, tcpOffset + 2);
        int seq = DnsPacketParser.readInt32(packet, tcpOffset + 4);
        int dataOffset = ((packet[tcpOffset + 12] >>> 4) & 0x0F) * 4;
        if (dataOffset < 20 || tcpOffset + dataOffset > totalLen) return;

        int flags = packet[tcpOffset + 13] & 0xFF;
        int payloadOffset = tcpOffset + dataOffset;
        int payloadLen = totalLen - payloadOffset;

        int srcIpInt = DnsPacketParser.readInt32(packet, 12);
        int dstIpInt = DnsPacketParser.readInt32(packet, 16);
        ConnKey key = new ConnKey(srcIpInt, srcPort, dstIpInt, dstPort);

        byte[] clientIp = new byte[]{packet[12], packet[13], packet[14], packet[15]};
        byte[] serverIp = new byte[]{packet[16], packet[17], packet[18], packet[19]};

        byte[] payloadCopy = null;
        if (payloadLen > 0) {
            payloadCopy = new byte[payloadLen];
            System.arraycopy(packet, payloadOffset, payloadCopy, 0, payloadLen);
        }

        final byte[] finalPayload = payloadCopy;
        pendingTasks.add(() -> processTcpEvent(key, clientIp, serverIp, seq, flags, finalPayload));
        if (selector != null) {
            selector.wakeup();
        }
    }

    private void processTcpEvent(ConnKey key, byte[] clientIp, byte[] serverIp,
                                 int seq, int flags, byte[] payload) {
        TcpSession session = sessions.get(key);

        if ((flags & FLAG_RST) != 0) {
            if (session != null) {
                closeAndRemove(session);
            }
            return;
        }

        if ((flags & FLAG_SYN) != 0 && (flags & FLAG_ACK) == 0) {
            if (session != null) {
                closeAndRemove(session);
            }
            startNewSession(key, clientIp, serverIp, seq);
            return;
        }

        if (session == null || session.closed) {
            if ((flags & FLAG_ACK) != 0 && (flags & FLAG_FIN) == 0) {
                sendTcpPacket(serverIp, key.dstPort, clientIp, key.srcPort,
                        0, seq + 1, FLAG_RST | FLAG_ACK, null, 0, false);
            }
            return;
        }

        session.lastActivityMs = System.currentTimeMillis();

        if (payload != null && payload.length > 0) {
            if (seq == session.expectedClientSeq) {
                session.expectedClientSeq += payload.length;
                session.toServerQueue.add(ByteBuffer.wrap(payload));
                updateInterestOps(session);
            }
            sendTcpPacket(session.serverIp, key.dstPort, session.clientIp, key.srcPort,
                    session.serverSeq, session.expectedClientSeq, FLAG_ACK, null, 0, false);
        }

        if ((flags & FLAG_FIN) != 0 && !session.clientFinReceived) {
            int finEnd = (payload != null ? payload.length : 0) + seq;
            if (finEnd == session.expectedClientSeq) {
                session.expectedClientSeq += 1;
            }
            session.clientFinReceived = true;
            sendTcpPacket(session.serverIp, key.dstPort, session.clientIp, key.srcPort,
                    session.serverSeq, session.expectedClientSeq, FLAG_ACK, null, 0, false);
            updateInterestOps(session);
        }
    }

    private void startNewSession(ConnKey key, byte[] clientIp, byte[] serverIp, int clientSeq) {
        TcpSession session = new TcpSession(key, clientIp, serverIp, clientSeq);
        try {
            SocketChannel channel = SocketChannel.open();
            if (!vpnService.protect(channel.socket())) {
                channel.close();
                return;
            }
            channel.configureBlocking(false);
            channel.socket().setTcpNoDelay(true);
            session.channel = channel;

            InetAddress targetAddr = InetAddress.getByAddress(serverIp);
            channel.connect(new InetSocketAddress(targetAddr, key.dstPort));

            SelectionKey selKey = channel.register(selector, SelectionKey.OP_CONNECT, session);
            session.selectionKey = selKey;
            sessions.put(key, session);
        } catch (IOException e) {
            Log.d(TAG, "فشل فتح قناة TCP: " + e.getMessage());
            sendTcpPacket(serverIp, key.dstPort, clientIp, key.srcPort,
                    0, clientSeq + 1, FLAG_RST | FLAG_ACK, null, 0, false);
            closeSessionQuietly(session);
        }
    }

    @Override
    public void run() {
        ByteBuffer readBuf = ByteBuffer.allocate(MAX_TCP_PAYLOAD);
        long lastCleanup = System.currentTimeMillis();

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
                    SelectionKey selKey = it.next();
                    it.remove();
                    if (!selKey.isValid()) continue;

                    TcpSession session = (TcpSession) selKey.attachment();
                    if (session == null || session.closed) continue;

                    try {
                        if (selKey.isConnectable()) {
                            handleConnect(session);
                        }
                        if (selKey.isValid() && selKey.isWritable()) {
                            handleWrite(session);
                        }
                        if (selKey.isValid() && selKey.isReadable()) {
                            handleRead(session, readBuf);
                        }
                    } catch (IOException e) {
                        sendTcpPacket(session.serverIp, session.key.dstPort,
                                session.clientIp, session.key.srcPort,
                                session.serverSeq, session.expectedClientSeq,
                                FLAG_RST | FLAG_ACK, null, 0, false);
                        closeAndRemove(session);
                    }
                }

                long now = System.currentTimeMillis();
                if (now - lastCleanup > 10_000L) {
                    cleanupIdleSessions(now);
                    lastCleanup = now;
                }
            } catch (IOException e) {
                if (running) {
                    Log.w(TAG, "خطأ في حلقة Selector TCP: " + e.getMessage());
                }
            }
        }
    }

    private void handleConnect(TcpSession session) throws IOException {
        if (session.channel.finishConnect()) {
            session.connected = true;
            session.lastActivityMs = System.currentTimeMillis();
            sendTcpPacket(session.serverIp, session.key.dstPort,
                    session.clientIp, session.key.srcPort,
                    session.serverSeq, session.expectedClientSeq,
                    FLAG_SYN | FLAG_ACK, null, 0, true);
            session.serverSeq += 1;
            updateInterestOps(session);
        }
    }

    private void handleWrite(TcpSession session) throws IOException {
        while (!session.toServerQueue.isEmpty()) {
            ByteBuffer buf = session.toServerQueue.peek();
            session.channel.write(buf);
            if (buf.hasRemaining()) {
                break;
            }
            session.toServerQueue.poll();
        }
        session.lastActivityMs = System.currentTimeMillis();

        if (session.toServerQueue.isEmpty() && session.clientFinReceived && session.connected) {
            try {
                session.channel.shutdownOutput();
            } catch (IOException ignored) {
            }
        }
        updateInterestOps(session);
    }

    private void handleRead(TcpSession session, ByteBuffer readBuf) throws IOException {
        readBuf.clear();
        int bytesRead = session.channel.read(readBuf);
        if (bytesRead == -1) {
            if (!session.serverFinSent) {
                sendTcpPacket(session.serverIp, session.key.dstPort,
                        session.clientIp, session.key.srcPort,
                        session.serverSeq, session.expectedClientSeq,
                        FLAG_FIN | FLAG_ACK, null, 0, false);
                session.serverSeq += 1;
                session.serverFinSent = true;
            }
            closeAndRemove(session);
            return;
        }
        if (bytesRead > 0) {
            session.lastActivityMs = System.currentTimeMillis();
            sendTcpPacket(session.serverIp, session.key.dstPort,
                    session.clientIp, session.key.srcPort,
                    session.serverSeq, session.expectedClientSeq,
                    FLAG_PSH | FLAG_ACK, readBuf.array(), bytesRead, false);
            session.serverSeq += bytesRead;
        }
    }

    private void updateInterestOps(TcpSession session) {
        if (session.selectionKey == null || !session.selectionKey.isValid()) return;
        if (!session.connected) {
            session.selectionKey.interestOps(SelectionKey.OP_CONNECT);
            return;
        }
        int ops = SelectionKey.OP_READ;
        if (!session.toServerQueue.isEmpty()) {
            ops |= SelectionKey.OP_WRITE;
        }
        session.selectionKey.interestOps(ops);
    }

    private void cleanupIdleSessions(long now) {
        for (Map.Entry<ConnKey, TcpSession> entry : sessions.entrySet()) {
            TcpSession s = entry.getValue();
            long timeout = s.connected ? IDLE_TIMEOUT_MS : CONNECT_TIMEOUT_MS;
            if (now - s.lastActivityMs > timeout) {
                closeAndRemove(s);
            }
        }
    }

    private void closeAndRemove(TcpSession session) {
        sessions.remove(session.key);
        closeSessionQuietly(session);
    }

    private void closeSessionQuietly(TcpSession session) {
        session.closed = true;
        if (session.selectionKey != null) {
            session.selectionKey.cancel();
        }
        if (session.channel != null) {
            try {
                session.channel.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void sendTcpPacket(byte[] srcIp, int srcPort, byte[] dstIp, int dstPort,
                               int seq, int ack, int flags,
                               byte[] payload, int payloadLen, boolean includeMss) {
        int ipHeaderLen = 20;
        int tcpHeaderLen = includeMss ? 24 : 20;
        int tcpTotalLen = tcpHeaderLen + payloadLen;
        int totalLen = ipHeaderLen + tcpTotalLen;

        byte[] packet = new byte[totalLen];

        packet[0] = 0x45;
        DnsPacketParser.writeUint16(packet, 2, totalLen);
        DnsPacketParser.writeUint16(packet, 4, (int) (System.nanoTime() & 0xFFFF));
        DnsPacketParser.writeUint16(packet, 6, 0x4000);
        packet[8] = 64;
        packet[9] = (byte) DnsPacketParser.PROTO_TCP;
        System.arraycopy(srcIp, 0, packet, 12, 4);
        System.arraycopy(dstIp, 0, packet, 16, 4);
        DnsPacketParser.writeUint16(packet, 10, DnsPacketParser.computeIpv4Checksum(packet, 0, ipHeaderLen));

        int t = ipHeaderLen;
        DnsPacketParser.writeUint16(packet, t, srcPort);
        DnsPacketParser.writeUint16(packet, t + 2, dstPort);
        DnsPacketParser.writeInt32(packet, t + 4, seq);
        DnsPacketParser.writeInt32(packet, t + 8, ack);
        packet[t + 12] = (byte) ((tcpHeaderLen / 4) << 4);
        packet[t + 13] = (byte) (flags & 0xFF);
        DnsPacketParser.writeUint16(packet, t + 14, 65535);

        if (includeMss) {
            packet[t + 20] = 2;
            packet[t + 21] = 4;
            DnsPacketParser.writeUint16(packet, t + 22, MAX_TCP_PAYLOAD);
        }

        if (payload != null && payloadLen > 0) {
            System.arraycopy(payload, 0, packet, t + tcpHeaderLen, payloadLen);
        }

        int tcpChecksum = DnsPacketParser.computeTransportChecksum(
                packet, 12, 16, DnsPacketParser.PROTO_TCP, t, tcpTotalLen);
        DnsPacketParser.writeUint16(packet, t + 16, tcpChecksum);

        tunWriter.writePacket(packet);
    }
}
