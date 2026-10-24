package net.bigtangle.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtangle.params.NetworkParameters;
import net.bigtangle.utils.Json;

/**
 * Beacon SlotData encodings. {@link #CLASS_JSON} is the original JSON form.
 * {@link #CLASS_COMPACT} is binary and references each attester by the hash160
 * of its ML-DSA pubkey instead of the full 2.6 KB key; decoding restores the
 * key via {@link ValidatorPubkeyIndex}, so signatures and message hashes are
 * identical in both forms.
 */
public final class SlotDataCodec {

    public static final String CLASS_JSON = "SlotData";
    public static final String CLASS_COMPACT = "SlotData2";

    private static final int VERSION = 2;

    private SlotDataCodec() {
    }

    public static boolean isSlotData(String dataClassName) {
        return CLASS_JSON.equals(dataClassName) || CLASS_COMPACT.equals(dataClassName);
    }

    /** The data class a beacon at {@code height} must use. */
    public static String classFor(NetworkParameters params, long height) {
        return height >= params.compactSlotDataHeight() ? CLASS_COMPACT : CLASS_JSON;
    }

    /**
     * Whether a beacon at {@code height} may carry {@code dataClassName}.
     * The writer's {@link #classFor} class is always accepted. Historical
     * blocks below {@link NetworkParameters#legacySlotDataAcceptedBelowHeight()}
     * may also carry the other encoding, so a restarted or new node can replay
     * pre-compact JSON beacons after the write side switched to SlotData2.
     */
    public static boolean acceptsClass(String dataClassName, NetworkParameters params, long height) {
        if (!isSlotData(dataClassName)) {
            return false;
        }
        if (classFor(params, height).equals(dataClassName)) {
            return true;
        }
        return height < params.legacySlotDataAcceptedBelowHeight();
    }

    public static Transaction toTransaction(NetworkParameters params, long height, SlotData sd) throws IOException {
        Transaction tx = new Transaction(params);
        String cls = classFor(params, height);
        tx.setDataClassName(cls);
        tx.setData(CLASS_COMPACT.equals(cls) ? encodeCompact(sd) : Json.jsonmapper().writeValueAsBytes(sd));
        return tx;
    }

    /** The SlotData of {@code tx}, or null when it carries none. */
    public static SlotData decode(Transaction tx) throws IOException {
        return decode(tx, Json.jsonmapper());
    }

    public static SlotData decode(Transaction tx, ObjectMapper jsonMapper) throws IOException {
        if (tx == null || tx.getData() == null) {
            return null;
        }
        if (CLASS_JSON.equals(tx.getDataClassName())) {
            return jsonMapper.readValue(tx.getData(), SlotData.class);
        }
        if (CLASS_COMPACT.equals(tx.getDataClassName())) {
            return decodeCompact(tx.getData());
        }
        return null;
    }

    /** The first SlotData carried by {@code block}, or null. */
    public static SlotData of(Block block) throws IOException {
        return of(block, Json.jsonmapper());
    }

    public static SlotData of(Block block, ObjectMapper jsonMapper) throws IOException {
        if (block == null || block.getTransactions() == null) {
            return null;
        }
        for (Transaction tx : block.getTransactions()) {
            if (isSlotData(tx.getDataClassName()) && tx.getData() != null) {
                return decode(tx, jsonMapper);
            }
        }
        return null;
    }

    public static byte[] encodeCompact(SlotData sd) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        out.writeByte(VERSION);
        out.writeLong(sd.getSlot());
        out.writeLong(sd.getEpoch());
        out.writeLong(sd.getProposerIndex());
        out.writeLong(sd.getFeePool());
        writeBytes(out, sd.getRandaoReveal());
        writeHash(out, sd.getParentHash());
        writeHash(out, sd.getDagStateRoot());
        writeHash(out, sd.getAttestationRoot());
        Sha256Hash[] roots = sd.getAttestationRoots();
        out.writeInt(roots == null ? -1 : roots.length);
        if (roots != null) {
            for (Sha256Hash h : roots) {
                writeHash(out, h);
            }
        }
        writeBytes(out, sd.getProposerSignature());
        List<AttestationData> atts = sd.getAttestations();
        out.writeInt(atts == null ? -1 : atts.size());
        if (atts != null) {
            for (AttestationData a : atts) {
                out.writeLong(a.getSlot());
                out.writeLong(a.getEpoch());
                out.writeLong(a.getSourceEpoch());
                out.writeLong(a.getTargetEpoch());
                writeHash(out, a.getBeaconBlockHash());
                writeHash(out, a.getSourceCheckpoint());
                writeHash(out, a.getTargetCheckpoint());
                writeBytes(out, a.getValidatorPubkey() == null ? null
                        : Utils.sha256hash160(a.getValidatorPubkey()));
                writeBytes(out, a.getBlsPubkey());
                writeBytes(out, a.getSignature());
            }
        }
        out.flush();
        return baos.toByteArray();
    }

    public static SlotData decodeCompact(byte[] data) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
        int version = in.readUnsignedByte();
        if (version != VERSION) {
            throw new IOException("unsupported compact SlotData version " + version);
        }
        SlotData sd = new SlotData();
        sd.setSlot(in.readLong());
        sd.setEpoch(in.readLong());
        sd.setProposerIndex(in.readLong());
        sd.setFeePool(in.readLong());
        sd.setRandaoReveal(readBytes(in));
        sd.setParentHash(readHash(in));
        sd.setDagStateRoot(readHash(in));
        sd.setAttestationRoot(readHash(in));
        int nRoots = in.readInt();
        if (nRoots >= 0) {
            Sha256Hash[] roots = new Sha256Hash[checkCount(nRoots)];
            for (int i = 0; i < nRoots; i++) {
                roots[i] = readHash(in);
            }
            sd.setAttestationRoots(roots);
        }
        sd.setProposerSignature(readBytes(in));
        int nAtts = in.readInt();
        if (nAtts >= 0) {
            List<AttestationData> atts = new ArrayList<>(checkCount(nAtts));
            for (int i = 0; i < nAtts; i++) {
                AttestationData a = new AttestationData();
                a.setSlot(in.readLong());
                a.setEpoch(in.readLong());
                a.setSourceEpoch(in.readLong());
                a.setTargetEpoch(in.readLong());
                a.setBeaconBlockHash(readHash(in));
                a.setSourceCheckpoint(readHash(in));
                a.setTargetCheckpoint(readHash(in));
                byte[] keyHash = readBytes(in);
                if (keyHash != null) {
                    byte[] key = ValidatorPubkeyIndex.resolve(keyHash);
                    if (key == null) {
                        throw new IOException("unknown attester " + Utils.HEX.encode(keyHash));
                    }
                    a.setValidatorPubkey(key);
                }
                a.setBlsPubkey(readBytes(in));
                a.setSignature(readBytes(in));
                atts.add(a);
            }
            sd.setAttestations(atts);
        }
        if (in.available() != 0) {
            throw new IOException("trailing bytes in compact SlotData");
        }
        return sd;
    }

    private static int checkCount(int n) throws IOException {
        if (n > 4096) {
            throw new IOException("compact SlotData count too large: " + n);
        }
        return n;
    }

    private static void writeBytes(DataOutputStream out, byte[] b) throws IOException {
        out.writeInt(b == null ? -1 : b.length);
        if (b != null) {
            out.write(b);
        }
    }

    private static byte[] readBytes(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0) {
            return null;
        }
        if (len > NetworkParameters.MAX_DEFAULT_BLOCK_SIZE) {
            throw new IOException("compact SlotData field too large: " + len);
        }
        byte[] b = new byte[len];
        in.readFully(b);
        return b;
    }

    private static void writeHash(DataOutputStream out, Sha256Hash h) throws IOException {
        out.writeBoolean(h != null);
        if (h != null) {
            out.write(h.getBytes());
        }
    }

    private static Sha256Hash readHash(DataInputStream in) throws IOException {
        if (!in.readBoolean()) {
            return null;
        }
        byte[] b = new byte[32];
        in.readFully(b);
        return Sha256Hash.wrap(b);
    }
}
