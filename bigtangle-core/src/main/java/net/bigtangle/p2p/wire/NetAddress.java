package net.bigtangle.p2p.wire;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.util.Arrays;

/**
 * Bitcoin-style network address: services (uint64 LE), 16-byte IP and a
 * big-endian port. IPv4 addresses are stored IPv4-mapped (::ffff:a.b.c.d).
 */
public record NetAddress(long services, byte[] ip, int port) {

    public static final int LENGTH = 8 + 16 + 2;
    public static final int UNSPECIFIED_PORT = 0;

    public NetAddress {
        if (ip == null || ip.length != 16) {
            throw new IllegalArgumentException("ip must be 16 bytes (IPv4-mapped)");
        }
        if (port < 0 || port > 0xffff) {
            throw new IllegalArgumentException("port out of range: " + port);
        }
        ip = ip.clone();
    }

    @Override
    public byte[] ip() {
        return ip.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof NetAddress a
                && services == a.services
                && port == a.port
                && Arrays.equals(ip, a.ip);
    }

    @Override
    public int hashCode() {
        return (int) (services ^ (services >>> 32)) * 31 + port * 31 + Arrays.hashCode(ip);
    }

    public static NetAddress unspecified() {
        return new NetAddress(0, new byte[16], UNSPECIFIED_PORT);
    }

    /**
     * A local listen address advertised in {@code version.addr_from}: the IP is
     * left unspecified (the peer substitutes the TCP source address) and only
     * the listening port is meaningful.
     */
    public static NetAddress unspecifiedWithPort(int port) {
        return new NetAddress(0, new byte[16], port);
    }

    /** True when the address carries no usable IP/port (never dial or gossip it). */
    public boolean isUnspecified() {
        return port == 0 && !hasIp();
    }

    public boolean hasIp() {
        for (byte b : ip) {
            if (b != 0) {
                return true;
            }
        }
        return false;
    }

    public static NetAddress fromHost(String host, int port) {
        try {
            return ofAddress(InetAddress.getByName(host), port);
        } catch (IOException e) {
            throw new IllegalArgumentException("cannot resolve host " + host, e);
        }
    }

    public static NetAddress ofAddress(InetAddress address, int port) {
        byte[] raw = address.getAddress();
        byte[] ip16;
        if (raw.length == 4) {
            ip16 = new byte[16];
            ip16[10] = (byte) 0xff;
            ip16[11] = (byte) 0xff;
            System.arraycopy(raw, 0, ip16, 12, 4);
        } else if (raw.length == 16) {
            ip16 = raw;
        } else {
            throw new IllegalArgumentException("unsupported address length " + raw.length);
        }
        return new NetAddress(0, ip16, port);
    }

    public String hostString() {
        try {
            if (isIpv4Mapped(ip)) {
                return (ip[12] & 0xff) + "." + (ip[13] & 0xff) + "."
                        + (ip[14] & 0xff) + "." + (ip[15] & 0xff);
            }
            return InetAddress.getByAddress(ip).getHostAddress();
        } catch (IOException e) {
            return "?";
        }
    }

    private static boolean isIpv4Mapped(byte[] ip) {
        for (int i = 0; i < 10; i++) {
            if (ip[i] != 0) {
                return false;
            }
        }
        return ip[10] == (byte) 0xff && ip[11] == (byte) 0xff;
    }

    public void write(DataOutputStream out) throws IOException {
        P2PWire.writeInt64LE(out, services);
        out.write(ip);
        P2PWire.writeUint16BE(out, port);
    }

    public static NetAddress read(DataInputStream in) throws IOException {
        long services = P2PWire.readInt64LE(in);
        byte[] ip = P2PWire.readFully(in, 16);
        int port = P2PWire.readUint16BE(in);
        return new NetAddress(services, ip, port);
    }
}
