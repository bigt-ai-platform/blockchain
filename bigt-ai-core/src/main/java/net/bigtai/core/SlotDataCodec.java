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

    private static final int VERSION = 6;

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

    /**
     * The proposer reveal carried by {@code block}'s compact SlotData, or null
     * when it carries none. Parses the canonical frame structurally WITHOUT
     * resolving attester pubkeys, so seed derivation never depends on a
     * node-local pubkey index.
     */
    public static byte[] proposerRevealOf(Block block) throws IOException {
        if (block == null || block.getTransactions() == null) {
            return null;
        }
        for (Transaction tx : block.getTransactions()) {
            if (isSlotData(tx.getDataClassName()) && tx.getData() != null) {
                return proposerReveal(tx.getData());
            }
        }
        return null;
    }

    /**
     * Extracts the proposer reveal from a compact SlotData frame without any
     * attester pubkey lookup. Validates the complete frame shape and trailing
     * bytes so a malformed payload cannot silently contribute a different seed.
     */
    public static byte[] proposerReveal(byte[] data) throws IOException {
        if (data == null) {
            throw new IOException("missing compact SlotData");
        }
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
        int version = in.readUnsignedByte();
        if (version != VERSION) {
            throw new IOException("unsupported compact SlotData version " + version);
        }
        for (int i = 0; i < 4; i++) {
            in.readLong(); // slot, epoch, proposerIndex, feePool
        }
        readHash(in); // parentHash
        readHash(in); // dagStateRoot
        readHash(in); // attestationRoot
        readFixedHash(in); // snapshotCommitment (32-byte boundary commitment)
        int nRoots = in.readInt();
        if (nRoots < -1 || nRoots > 4096) {
            throw new IOException("compact SlotData root count is not canonical: " + nRoots);
        }
        for (int i = 0; i < nRoots; i++) {
            readHash(in);
        }
        readBytesStrict(in); // proposerSignature
        byte[] proposerReveal = readBytesStrict(in);
        int nAtts = in.readInt();
        if (nAtts < -1 || nAtts > 4096) {
            throw new IOException("compact SlotData attestation count is not canonical: " + nAtts);
        }
        for (int i = 0; i < nAtts; i++) {
            for (int j = 0; j < 4; j++) {
                in.readLong(); // slot, epoch, sourceEpoch, targetEpoch
            }
            readHash(in); // beaconBlockHash
            readHash(in); // sourceCheckpoint
            readHash(in); // targetCheckpoint
            readBytesStrict(in); // validator key hash
            readBytesStrict(in); // signature
            readBytesStrict(in); // randao commitment
            readBytesStrict(in); // randao reveal
            readBytesStrict(in); // bridge checkpoint sidecar signature
        }
        if (in.available() != 0) {
            throw new IOException("trailing bytes in compact SlotData");
        }
        return proposerReveal;
    }

    /**
     * Slot of the first compact SlotData carried by {@code block}, or -1 when
     * the block carries none. Parses the complete frame structurally without
     * resolving attester pubkeys, so callers that only need the slot (for
     * example a confirmed-block epoch-boundary scan) do not depend on a
     * node-local pubkey index.
     */
    public static long slotOf(Block block) throws IOException {
        if (block == null || block.getTransactions() == null) {
            return -1L;
        }
        for (Transaction tx : block.getTransactions()) {
            if (isSlotData(tx.getDataClassName()) && tx.getData() != null) {
                return slotOf(tx.getData());
            }
        }
        return -1L;
    }

    /**
     * Slot of a compact SlotData frame without any attester pubkey lookup.
     * Validates the complete frame shape and trailing bytes first.
     */
    public static long slotOf(byte[] data) throws IOException {
        proposerReveal(data);
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
        int version = in.readUnsignedByte();
        if (version != VERSION) {
            throw new IOException("unsupported compact SlotData version " + version);
        }
        return in.readLong();
    }


    /**
     * Canonical transaction hash of a compact SlotData payload with the
     * proposer signature replaced by an empty byte array. This is the identity
     * input used when a relayed beacon is hashed before its attester keys are
     * indexed locally: it parses and re-encodes the canonical frame WITHOUT
     * resolving any validator pubkey, rejects non-round-tripping bytes, and
     * never preserves raw encoding details in the identity.
     */
    public static Sha256Hash transactionHashWithZeroProposerSignature(
            NetworkParameters params, byte[] data) {
        if (params == null || data == null) {
            return null;
        }
        try {
            byte[] zeroed = canonicalizeWithZeroProposerSignature(data);
            Transaction tx = new Transaction(params);
            tx.setDataClassName(CLASS_COMPACT);
            tx.setData(zeroed);
            return tx.getHash();
        } catch (Exception e) {
            return null;
        }
    }

    /** Reject a compact SlotData that does not round-trip through its canonical encoding. */
    public static void requireCanonicalCompact(byte[] data) throws IOException {
        canonicalizeWithZeroProposerSignature(data);
    }

    /**
     * C3 (latest review): the SlotData carrier transaction itself is part of
     * the beacon wire encoding, while {@link BeaconCommitment} rebuilds the
     * SlotData transaction from its data payload. A carrier that differs in
     * any other transaction field (version, lock time, inputs, outputs, memo,
     * data signature, PQ bundles, ...) must therefore be rejected before a
     * beacon identity is assigned.
     *
     * <p>This compares the complete serialized transaction against the one
     * canonical carrier for the same compact payload, without resolving any
     * attester pubkeys.</p>
     */
    public static void requireCanonicalTransactionCarrier(NetworkParameters params, Transaction tx)
            throws IOException {
        if (params == null || tx == null) {
            throw new IOException("missing SlotData carrier");
        }
        if (!isSlotData(tx.getDataClassName()) || tx.getData() == null) {
            throw new IOException("not a compact SlotData carrier");
        }
        requireCanonicalCompact(tx.getData());
        Transaction canonical = new Transaction(params);
        canonical.setDataClassName(CLASS_COMPACT);
        canonical.setData(tx.getData());
        byte[] expected = canonical.unsafeBitcoinSerialize();
        byte[] actual = tx.unsafeBitcoinSerialize();
        if (!java.util.Arrays.equals(expected, actual)) {
            throw new IOException("non-canonical SlotData transaction carrier");
        }
    }

    /** Non-throwing form used by identity derivation to fail closed. */
    public static boolean isCanonicalTransactionCarrier(NetworkParameters params, Transaction tx) {
        try {
            requireCanonicalTransactionCarrier(params, tx);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Parse the compact frame structurally (no pubkey lookup) and return the
     * canonical encoding with an empty proposer signature. Throws IOException
     * when the input is malformed or is not its own canonical encoding.
     */
    private static byte[] canonicalizeWithZeroProposerSignature(byte[] data) throws IOException {
        if (data == null) {
            throw new IOException("missing compact SlotData");
        }
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
        ByteArrayOutputStream canonicalOut = new ByteArrayOutputStream(data.length);
        ByteArrayOutputStream zeroedOut = new ByteArrayOutputStream(data.length);
        DataOutputStream canonical = new DataOutputStream(canonicalOut);
        DataOutputStream zeroed = new DataOutputStream(zeroedOut);
        int version = in.readUnsignedByte();
        if (version != VERSION) {
            throw new IOException("unsupported compact SlotData version " + version);
        }
        canonical.writeByte(version);
        zeroed.writeByte(version);
        copyLong(in, canonical, zeroed); // slot
        copyLong(in, canonical, zeroed); // epoch
        copyLong(in, canonical, zeroed); // proposerIndex
        copyLong(in, canonical, zeroed); // feePool
        copyHash(in, canonical, zeroed);
        copyHash(in, canonical, zeroed);
        copyHash(in, canonical, zeroed);
        copyFixedHash(in, canonical, zeroed); // snapshotCommitment
        int nRoots = in.readInt();
        if (nRoots < -1 || nRoots > 4096) {
            throw new IOException("compact SlotData root count is not canonical: " + nRoots);
        }
        canonical.writeInt(nRoots);
        zeroed.writeInt(nRoots);
        for (int i = 0; i < nRoots; i++) {
            copyHash(in, canonical, zeroed);
        }
        byte[] proposerSignature = readBytesStrict(in);
        writeBytes(canonical, proposerSignature);
        // The identity always zeroes the proposer signature to an EMPTY array
        // (length 0), matching SlotData.copyWithoutProposerSignature().
        writeBytes(zeroed, new byte[0]);
        copyBytes(in, canonical, zeroed); // proposer reveal
        int nAtts = in.readInt();
        if (nAtts < -1 || nAtts > 4096) {
            throw new IOException("compact SlotData attestation count is not canonical: " + nAtts);
        }
        canonical.writeInt(nAtts);
        zeroed.writeInt(nAtts);
        for (int i = 0; i < nAtts; i++) {
            copyLong(in, canonical, zeroed); // slot
            copyLong(in, canonical, zeroed); // epoch
            copyLong(in, canonical, zeroed); // sourceEpoch
            copyLong(in, canonical, zeroed); // targetEpoch
            copyHash(in, canonical, zeroed); // beaconBlockHash
            copyHash(in, canonical, zeroed); // sourceCheckpoint
            copyHash(in, canonical, zeroed); // targetCheckpoint
            copyBytes(in, canonical, zeroed); // validator key hash
            copyBytes(in, canonical, zeroed); // signature
            copyBytes(in, canonical, zeroed); // randao commitment
            copyBytes(in, canonical, zeroed); // randao reveal
            copyBytes(in, canonical, zeroed); // bridge checkpoint sidecar signature
        }
        if (in.available() != 0) {
            throw new IOException("trailing bytes in compact SlotData");
        }
        canonical.flush();
        zeroed.flush();
        byte[] canonicalBytes = canonicalOut.toByteArray();
        if (!java.util.Arrays.equals(canonicalBytes, data)) {
            throw new IOException("non-canonical compact SlotData encoding");
        }
        return zeroedOut.toByteArray();
    }

    private static void copyLong(DataInputStream in, DataOutputStream canonical, DataOutputStream zeroed)
            throws IOException {
        long value = in.readLong();
        canonical.writeLong(value);
        zeroed.writeLong(value);
    }

    private static void copyHash(DataInputStream in, DataOutputStream canonical, DataOutputStream zeroed)
            throws IOException {
        int flag = in.readUnsignedByte();
        if (flag == 0) {
            canonical.writeByte(0);
            zeroed.writeByte(0);
            return;
        }
        if (flag != 1) {
            throw new IOException("non-canonical SlotData hash flag " + flag);
        }
        byte[] b = new byte[32];
        in.readFully(b);
        canonical.writeByte(1);
        canonical.write(b);
        zeroed.writeByte(1);
        zeroed.write(b);
    }

    private static void copyFixedHash(DataInputStream in, DataOutputStream canonical,
            DataOutputStream zeroed) throws IOException {
        byte[] b = readFixedHash(in);
        canonical.write(b);
        zeroed.write(b);
    }

    private static void copyBytes(DataInputStream in, DataOutputStream canonical, DataOutputStream zeroed)
            throws IOException {
        byte[] value = readBytesStrict(in);
        writeBytes(canonical, value);
        writeBytes(zeroed, value);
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
        writeFixedHash(out, sd.getSnapshotCommitment());
        Sha256Hash[] roots = sd.getAttestationRoots();
        out.writeInt(roots == null ? -1 : roots.length);
        if (roots != null) {
            for (Sha256Hash h : roots) {
                writeHash(out, h);
            }
        }
        writeBytes(out, sd.getProposerSignature());
        writeBytes(out, sd.getProposerReveal());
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
                // H1: the vote signature covers the bridge checkpoint sidecar,
                // so it must survive the compact encoding unchanged.
                writeBytes(out, a.getBridgeCheckpointSignature());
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
        sd.setSnapshotCommitment(Sha256Hash.wrap(readFixedHash(in)));
        int nRoots = in.readInt();
        if (nRoots < -1) {
            throw new IOException("non-canonical compact SlotData root count: " + nRoots);
        }
        if (nRoots >= 0) {
            Sha256Hash[] roots = new Sha256Hash[checkCount(nRoots)];
            for (int i = 0; i < nRoots; i++) {
                roots[i] = readHash(in);
            }
            sd.setAttestationRoots(roots);
        }
        sd.setProposerSignature(readBytes(in));
        sd.setProposerReveal(readBytes(in));
        int nAtts = in.readInt();
        if (nAtts < -1) {
            throw new IOException("non-canonical compact SlotData attestation count: " + nAtts);
        }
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
                a.setBridgeCheckpointSignature(readBytes(in));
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
        if (n < 0 || n > 4096) {
            throw new IOException("compact SlotData count out of range: " + n);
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
        if (len == -1) {
            return null;
        }
        if (len < 0) {
            throw new IOException("non-canonical compact SlotData length: " + len);
        }
        if (len > NetworkParameters.MAX_DEFAULT_BLOCK_SIZE) {
            throw new IOException("compact SlotData field too large: " + len);
        }
        byte[] b = new byte[len];
        in.readFully(b);
        return b;
    }

    private static byte[] readBytesStrict(DataInputStream in) throws IOException {
        return readBytes(in);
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

    /**
     * R12 boundary commitment is a fixed 32-byte field (ZERO_HASH when not a
     * boundary beacon), not a nullable hash flag: every canonical frame
     * carries exactly 32 bytes here.
     */
    private static void writeFixedHash(DataOutputStream out, Sha256Hash h) throws IOException {
        out.write(h == null ? Sha256Hash.ZERO_HASH.getBytes() : h.getBytes());
    }

    private static byte[] readFixedHash(DataInputStream in) throws IOException {
        byte[] b = new byte[32];
        in.readFully(b);
        return b;
    }
}
