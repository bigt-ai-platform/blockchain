package net.bigtai.bridge.lightclient;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import net.bigtai.core.Sha256Hash;

/**
 * C2/C3 (latest review): a standalone light-client state update. It carries
 * only a verified finality certificate chain, so a destination chain can
 * advance its source light client across an idle gap without waiting for a
 * lock/mint or burn/anchor event. Long gaps are split into consecutive
 * updates, each within the certificate-chain byte budget.
 */
public final class BridgeLightClientUpdate {

    private static final int FORMAT_VERSION = 1;
    private static final byte[] DOMAIN =
            "bigtai/bridge-update/v1".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_CERTIFICATES = 256;
    private static final int MAX_CERTIFICATE_BYTES = 1 << 20;

    private final String sourceChainId;
    private final long checkpointEpoch;
    private final Sha256Hash checkpointHash;
    private final Sha256Hash confirmedRoot;
    private final List<BridgeCheckpointCertificate> certificates;

    public BridgeLightClientUpdate(String sourceChainId, long checkpointEpoch,
            Sha256Hash checkpointHash, Sha256Hash confirmedRoot,
            List<BridgeCheckpointCertificate> certificates) {
        if (sourceChainId == null || sourceChainId.isEmpty()) {
            throw new IllegalArgumentException("sourceChainId is required");
        }
        if (checkpointEpoch <= 0 || checkpointHash == null || confirmedRoot == null) {
            throw new IllegalArgumentException("invalid bridge light-client update checkpoint");
        }
        if (certificates == null || certificates.isEmpty()
                || certificates.size() > MAX_CERTIFICATES) {
            throw new IllegalArgumentException("invalid bridge light-client update certificates");
        }
        this.sourceChainId = sourceChainId;
        this.checkpointEpoch = checkpointEpoch;
        this.checkpointHash = checkpointHash;
        this.confirmedRoot = confirmedRoot;
        this.certificates = Collections.unmodifiableList(new ArrayList<>(certificates));
    }

    public String getSourceChainId() {
        return sourceChainId;
    }

    public long getCheckpointEpoch() {
        return checkpointEpoch;
    }

    public Sha256Hash getCheckpointHash() {
        return checkpointHash;
    }

    public Sha256Hash getConfirmedRoot() {
        return confirmedRoot;
    }

    public List<BridgeCheckpointCertificate> getCertificates() {
        return certificates;
    }

    public byte[] toByteArray() {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.write(DOMAIN);
            out.writeInt(FORMAT_VERSION);
            byte[] chain = sourceChainId.getBytes(StandardCharsets.UTF_8);
            out.writeInt(chain.length);
            out.write(chain);
            out.writeLong(checkpointEpoch);
            out.write(checkpointHash.getBytes());
            out.write(confirmedRoot.getBytes());
            out.writeInt(certificates.size());
            for (BridgeCheckpointCertificate cert : certificates) {
                byte[] certBytes = cert.toByteArray();
                if (certBytes.length > MAX_CERTIFICATE_BYTES) {
                    throw new IOException("certificate too large");
                }
                out.writeInt(certBytes.length);
                out.write(certBytes);
            }
            out.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("cannot encode bridge light-client update", e);
        }
    }

    public static BridgeLightClientUpdate parse(byte[] raw) throws IOException {
        if (raw == null || raw.length == 0) {
            throw new IOException("missing bridge light-client update");
        }
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw));
        byte[] domain = new byte[DOMAIN.length];
        in.readFully(domain);
        if (!java.util.Arrays.equals(domain, DOMAIN)) {
            throw new IOException("unsupported bridge light-client update domain");
        }
        int version = in.readInt();
        if (version != FORMAT_VERSION) {
            throw new IOException("unsupported bridge light-client update version " + version);
        }
        String chainId = readString(in, 512);
        long epoch = in.readLong();
        byte[] checkpoint = readFixed(in, Sha256Hash.LENGTH);
        byte[] root = readFixed(in, Sha256Hash.LENGTH);
        int certCount = checkedLength(in.readInt(), in.available(), MAX_CERTIFICATES);
        if (certCount <= 0) {
            throw new IOException("bridge light-client update has no certificates");
        }
        List<BridgeCheckpointCertificate> certs = new ArrayList<>(certCount);
        for (int i = 0; i < certCount; i++) {
            int len = checkedLength(in.readInt(), in.available(), MAX_CERTIFICATE_BYTES);
            if (len <= 0) {
                throw new IOException("invalid empty certificate");
            }
            certs.add(BridgeCheckpointCertificate.parse(readFixed(in, len)));
        }
        if (in.available() != 0) {
            throw new IOException("trailing bytes in bridge light-client update");
        }
        try {
            return new BridgeLightClientUpdate(chainId, epoch, Sha256Hash.wrap(checkpoint),
                    Sha256Hash.wrap(root), certs);
        } catch (IllegalArgumentException e) {
            throw new IOException("malformed bridge light-client update", e);
        }
    }

    private static int checkedLength(int length, int available, int cap) throws IOException {
        if (length < 0 || length > cap || length > available) {
            throw new IOException("invalid bridge light-client update field length " + length);
        }
        return length;
    }

    private static String readString(DataInputStream in, int max) throws IOException {
        int len = checkedLength(in.readInt(), in.available(), max);
        if (len <= 0) {
            throw new IOException("empty bridge light-client update string");
        }
        return new String(readFixed(in, len), StandardCharsets.UTF_8);
    }

    private static byte[] readFixed(DataInputStream in, int len) throws IOException {
        if (len < 0 || len > in.available()) {
            throw new IOException("truncated bridge light-client update");
        }
        byte[] bytes = new byte[len];
        in.readFully(bytes);
        return bytes;
    }
}
