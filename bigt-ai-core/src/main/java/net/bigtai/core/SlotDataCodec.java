package net.bigtai.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import net.bigtai.params.NetworkParameters;

/**
 * Compact binary beacon SlotData: each attester is referenced by the hash160
 * of its ML-DSA pubkey and restored via {@link ValidatorPubkeyIndex}.
 */
public final class SlotDataCodec {

    public static final String CLASS_COMPACT = "SlotData2";

    private static final int VERSION = 3;

    private SlotDataCodec() {
    }

    public static boolean isSlotData(String dataClassName) {
        return CLASS_COMPACT.equals(dataClassName);
    }

    public static Transaction toTransaction(NetworkParameters params, SlotData sd) throws IOException {
        Transaction tx = new Transaction(params);
        tx.setDataClassName(CLASS_COMPACT);
        tx.setData(encodeCompact(sd));
        return tx;
    }

    /** The SlotData of {@code tx}, or null when it carries none. */
    public static SlotData decode(Transaction tx) throws IOException {
        if (tx == null || tx.getData() == null || !isSlotData(tx.getDataClassName())) {
            return null;
        }
        return decodeCompact(tx.getData());
    }

    /** The first SlotData carried by {@code block}, or null. */
    public static SlotData of(Block block) throws IOException {
        if (block == null || block.getTransactions() == null) {
            return null;
        }
        for (Transaction tx : block.getTransactions()) {
            if (isSlotData(tx.getDataClassName()) && tx.getData() != null) {
                return decode(tx);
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
                writeBytes(out, a.getSignature());
                // H11 commit–reveal RANDAO carrier (nullable, length-framed).
                writeBytes(out, a.getRandaoCommitment());
                writeBytes(out, a.getRandaoReveal());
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
                        // VAL-N4 (2026-12-12 review): a node-local index miss is
                        // missing state, not a malformed SlotData. A peer that
                        // has the attester key accepts the same block, so decode
                        // defers (PubkeyLookupException is transient to
                        // validation) instead of throwing IOException and
                        // making the block Invalid on this node alone.
                        throw new PubkeyLookupException(
                                "attester key not indexed yet: " + Utils.HEX.encode(keyHash), null);
                    }
                    a.setValidatorPubkey(key);
                }
                a.setSignature(readBytes(in));
                a.setRandaoCommitment(readBytes(in));
                a.setRandaoReveal(readBytes(in));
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
        // VAL-N1 (2026-12-11 review): only 0/1 are canonical. readBoolean()
        // accepts 0x02 and re-encodes it as 0x01, so a relayer could change the
        // wire bytes without changing the proposer commitment.
        int flag = in.readUnsignedByte();
        if (flag == 0) {
            return null;
        }
        if (flag != 1) {
            throw new IOException("non-canonical SlotData hash flag " + flag);
        }
        byte[] b = new byte[32];
        in.readFully(b);
        return Sha256Hash.wrap(b);
    }
}
