package com.adblocker.app;

import java.util.Arrays;
import java.util.Locale;

/**
 * محلل وباني حزم IPv4 وUDP وDNS يدوياً بدون أي مكتبات خارجية.
 */
public final class DnsPacketParser {

    public static final int PROTO_TCP = 6;
    public static final int PROTO_UDP = 17;
    public static final int DNS_PORT = 53;

    public static final int TYPE_A = 1;
    public static final int TYPE_AAAA = 28;

    private DnsPacketParser() {
    }

    public static class DnsQuery {
        public final byte[] srcIp;
        public final byte[] dstIp;
        public final int srcPort;
        public final int dstPort;
        public final int ipHeaderLen;
        public final int dnsOffset;
        public final int dnsLength;
        public final int transactionId;
        public final int questionEndOffset;
        public final int queryType;
        public final int queryClass;
        public final String domain;

        public DnsQuery(byte[] srcIp, byte[] dstIp, int srcPort, int dstPort,
                        int ipHeaderLen, int dnsOffset, int dnsLength,
                        int transactionId, int questionEndOffset,
                        int queryType, int queryClass, String domain) {
            this.srcIp = srcIp;
            this.dstIp = dstIp;
            this.srcPort = srcPort;
            this.dstPort = dstPort;
            this.ipHeaderLen = ipHeaderLen;
            this.dnsOffset = dnsOffset;
            this.dnsLength = dnsLength;
            this.transactionId = transactionId;
            this.questionEndOffset = questionEndOffset;
            this.queryType = queryType;
            this.queryClass = queryClass;
            this.domain = domain;
        }
    }

    public static int readUint16(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
    }

    public static void writeUint16(byte[] data, int offset, int value) {
        data[offset] = (byte) ((value >>> 8) & 0xFF);
        data[offset + 1] = (byte) (value & 0xFF);
    }

    public static int readInt32(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 24)
                | ((data[offset + 1] & 0xFF) << 16)
                | ((data[offset + 2] & 0xFF) << 8)
                | (data[offset + 3] & 0xFF);
    }

    public static void writeInt32(byte[] data, int offset, int value) {
        data[offset] = (byte) ((value >>> 24) & 0xFF);
        data[offset + 1] = (byte) ((value >>> 16) & 0xFF);
        data[offset + 2] = (byte) ((value >>> 8) & 0xFF);
        data[offset + 3] = (byte) (value & 0xFF);
    }

    public static int getIpv4Protocol(byte[] packet, int length) {
        if (length < 20) return -1;
        int version = (packet[0] >>> 4) & 0x0F;
        if (version != 4) return -1;
        int ihl = (packet[0] & 0x0F) * 4;
        if (ihl < 20 || ihl > length) return -1;
        return packet[9] & 0xFF;
    }

    public static DnsQuery parseDnsQuery(byte[] packet, int length) {
        if (getIpv4Protocol(packet, length) != PROTO_UDP) return null;

        int ihl = (packet[0] & 0x0F) * 4;
        int totalLen = Math.min(readUint16(packet, 2), length);
        if (totalLen < ihl + 8 + 12) return null;

        int srcPort = readUint16(packet, ihl);
        int dstPort = readUint16(packet, ihl + 2);
        if (dstPort != DNS_PORT) return null;

        int udpLen = readUint16(packet, ihl + 4);
        int dnsOffset = ihl + 8;
        int dnsLen = Math.min(udpLen - 8, totalLen - dnsOffset);
        if (dnsLen < 12) return null;

        int flags = readUint16(packet, dnsOffset + 2);
        if ((flags & 0x8000) != 0) return null;

        int qdCount = readUint16(packet, dnsOffset + 4);
        if (qdCount < 1) return null;

        int txId = readUint16(packet, dnsOffset);

        StringBuilder domainBuilder = new StringBuilder(64);
        int pos = dnsOffset + 12;
        int qnameEnd = -1;
        int jumps = 0;
        boolean jumped = false;

        while (pos < dnsOffset + dnsLen && jumps < 10) {
            int labelLen = packet[pos] & 0xFF;
            if (labelLen == 0) {
                if (!jumped) {
                    qnameEnd = pos + 1;
                }
                break;
            }
            if ((labelLen & 0xC0) == 0xC0) {
                if (pos + 1 >= dnsOffset + dnsLen) return null;
                if (!jumped) {
                    qnameEnd = pos + 2;
                    jumped = true;
                }
                int pointer = ((labelLen & 0x3F) << 8) | (packet[pos + 1] & 0xFF);
                pos = dnsOffset + pointer;
                jumps++;
                continue;
            }
            if (labelLen > 63 || pos + 1 + labelLen > dnsOffset + dnsLen) {
                return null;
            }
            if (domainBuilder.length() > 0) {
                domainBuilder.append('.');
            }
            for (int i = 0; i < labelLen; i++) {
                domainBuilder.append((char) (packet[pos + 1 + i] & 0xFF));
            }
            pos += 1 + labelLen;
        }

        if (qnameEnd < 0 || qnameEnd + 4 > dnsOffset + dnsLen) {
            return null;
        }

        String domain = domainBuilder.toString().toLowerCase(Locale.ROOT);
        if (domain.isEmpty()) return null;

        int qType = readUint16(packet, qnameEnd);
        int qClass = readUint16(packet, qnameEnd + 2);

        byte[] srcIp = Arrays.copyOfRange(packet, 12, 16);
        byte[] dstIp = Arrays.copyOfRange(packet, 16, 20);

        return new DnsQuery(
                srcIp, dstIp, srcPort, dstPort,
                ihl, dnsOffset, dnsLen,
                txId, qnameEnd + 4,
                qType, qClass, domain
        );
    }

    public static byte[] buildBlockedResponse(byte[] originalPacket, DnsQuery query) {
        int questionLen = query.questionEndOffset - (query.dnsOffset + 12);
        int answerLen = 0;
        int rdLength = 0;

        if (query.queryType == TYPE_A) {
            rdLength = 4;
            answerLen = 12 + rdLength;
        } else if (query.queryType == TYPE_AAAA) {
            rdLength = 16;
            answerLen = 12 + rdLength;
        }

        byte[] dnsResp = new byte[12 + questionLen + answerLen];

        writeUint16(dnsResp, 0, query.transactionId);
        writeUint16(dnsResp, 2, 0x8180);
        writeUint16(dnsResp, 4, 1);
        writeUint16(dnsResp, 6, answerLen > 0 ? 1 : 0);
        writeUint16(dnsResp, 8, 0);
        writeUint16(dnsResp, 10, 0);

        System.arraycopy(originalPacket, query.dnsOffset + 12, dnsResp, 12, questionLen);

        if (answerLen > 0) {
            int ansOffset = 12 + questionLen;
            writeUint16(dnsResp, ansOffset, 0xC00C);
            writeUint16(dnsResp, ansOffset + 2, query.queryType);
            writeUint16(dnsResp, ansOffset + 4, query.queryClass);
            writeInt32(dnsResp, ansOffset + 6, 60);
            writeUint16(dnsResp, ansOffset + 10, rdLength);
        }

        return wrapUdpResponse(query.dstIp, query.dstPort, query.srcIp, query.srcPort, dnsResp, dnsResp.length);
    }

    public static byte[] wrapUdpResponse(byte[] srcIp, int srcPort,
                                         byte[] dstIp, int dstPort,
                                         byte[] payload, int payloadLen) {
        int ipHeaderLen = 20;
        int udpLen = 8 + payloadLen;
        int totalLen = ipHeaderLen + udpLen;

        byte[] packet = new byte[totalLen];

        packet[0] = 0x45;
        packet[1] = 0x00;
        writeUint16(packet, 2, totalLen);
        writeUint16(packet, 4, (int) (System.nanoTime() & 0xFFFF));
        writeUint16(packet, 6, 0x4000);
        packet[8] = 64;
        packet[9] = (byte) PROTO_UDP;
        writeUint16(packet, 10, 0);
        System.arraycopy(srcIp, 0, packet, 12, 4);
        System.arraycopy(dstIp, 0, packet, 16, 4);
        writeUint16(packet, 10, computeIpv4Checksum(packet, 0, ipHeaderLen));

        writeUint16(packet, 20, srcPort);
        writeUint16(packet, 22, dstPort);
        writeUint16(packet, 24, udpLen);
        writeUint16(packet, 26, 0);

        System.arraycopy(payload, 0, packet, 28, payloadLen);

        int udpChecksum = computeTransportChecksum(packet, 12, 16, PROTO_UDP, 20, udpLen);
        writeUint16(packet, 26, udpChecksum == 0 ? 0xFFFF : udpChecksum);

        return packet;
    }

    public static int computeIpv4Checksum(byte[] buf, int offset, int length) {
        long sum = 0;
        int end = offset + length;
        for (int i = offset; i < end - 1; i += 2) {
            sum += ((buf[i] & 0xFF) << 8) | (buf[i + 1] & 0xFF);
        }
        if ((length & 1) == 1) {
            sum += (buf[end - 1] & 0xFF) << 8;
        }
        while ((sum >>> 16) != 0) {
            sum = (sum & 0xFFFF) + (sum >>> 16);
        }
        return (int) (~sum & 0xFFFF);
    }

    public static int computeTransportChecksum(byte[] packet, int srcIpOffset, int dstIpOffset,
                                               int protocol, int transportOffset, int transportLen) {
        long sum = 0;

        sum += ((packet[srcIpOffset] & 0xFF) << 8) | (packet[srcIpOffset + 1] & 0xFF);
        sum += ((packet[srcIpOffset + 2] & 0xFF) << 8) | (packet[srcIpOffset + 3] & 0xFF);
        sum += ((packet[dstIpOffset] & 0xFF) << 8) | (packet[dstIpOffset + 1] & 0xFF);
        sum += ((packet[dstIpOffset + 2] & 0xFF) << 8) | (packet[dstIpOffset + 3] & 0xFF);
        sum += protocol;
        sum += transportLen;

        int end = transportOffset + transportLen;
        for (int i = transportOffset; i < end - 1; i += 2) {
            sum += ((packet[i] & 0xFF) << 8) | (packet[i + 1] & 0xFF);
        }
        if ((transportLen & 1) == 1) {
            sum += (packet[end - 1] & 0xFF) << 8;
        }
        while ((sum >>> 16) != 0) {
            sum = (sum & 0xFFFF) + (sum >>> 16);
        }
        return (int) (~sum & 0xFFFF);
    }

    public static String ipToString(byte[] ip, int offset) {
        return (ip[offset] & 0xFF) + "."
                + (ip[offset + 1] & 0xFF) + "."
                + (ip[offset + 2] & 0xFF) + "."
                + (ip[offset + 3] & 0xFF);
    }
}
