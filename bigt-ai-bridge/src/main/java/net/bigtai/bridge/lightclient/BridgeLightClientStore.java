package net.bigtai.bridge.lightclient;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.store.BlockStoreInterface;

/**
 * Durable bridge light-client state stored in the chain's own {@code pos_state}
 * table. Verification is deterministic from this state plus self-contained
 * certificates; applying an anchor and rolling it back on reorg are atomic
 * with the block confirmation record.
 */
public final class BridgeLightClientStore {

    public static final String SERVICE = "bridge_light_client";
    private static final int FORMAT_VERSION = 1;
    private static final int MAX_STATE_BYTES = 1 << 20;

    private BridgeLightClientStore() {
        throw new AssertionError("no instances");
    }

    public static String currentKey(String chainId) {
        return "current:" + chainId;
    }

    public static String historyKey(String chainId, long epoch, Sha256Hash checkpointHash) {
        return "history:" + chainId + ":" + epoch + ":"
                + (checkpointHash == null ? "" : checkpointHash.toString());
    }

    public static String appliedKey(String sourceChainId, Sha256Hash anchorBlockHash) {
        return "applied:" + sourceChainId + ":"
                + (anchorBlockHash == null ? "" : anchorBlockHash.toString());
    }

    /** Decode the genesis-fixed bootstrap state for a source chain, or null. */
    public static BridgeLightClientState bootstrap(NetworkParameters params, String sourceChainId)
            throws BridgeLightClientException {
        if (params == null || sourceChainId == null) {
            return null;
        }
        String spec = params.getBridgeBootstrapState(sourceChainId);
        if (spec == null || spec.trim().isEmpty()) {
            return null;
        }
        String[] fields = spec.trim().split(":", 3);
        if (fields.length != 3) {
            throw new BridgeLightClientException(
                    "malformed bridge bootstrap state for " + sourceChainId);
        }
        try {
            long epoch = Long.parseLong(fields[0]);
            byte[] hashBytes = Utils.HEX.decode(fields[1]);
            byte[] setBytes = Utils.HEX.decode(fields[2]);
            if (epoch < 0 || hashBytes.length != Sha256Hash.LENGTH) {
                throw new IllegalArgumentException("invalid bootstrap epoch/hash");
            }
            ValidatorSetSnapshot set = ValidatorSetSnapshot.parse(setBytes);
            return new BridgeLightClientState(sourceChainId, epoch,
                    Sha256Hash.wrap(hashBytes), Sha256Hash.ZERO_HASH, set);
        } catch (Exception e) {
            throw new BridgeLightClientException(
                    "cannot decode bridge bootstrap state for " + sourceChainId, e);
        }
    }

    /** Reads the stored state, falling back to the genesis bootstrap state. */
    public static BridgeLightClientState current(String sourceChainId, NetworkParameters params,
            BlockStoreInterface store) throws BridgeLightClientException {
        if (sourceChainId == null || store == null) {
            throw new BridgeLightClientException("missing bridge light-client store context");
        }
        try {
            byte[] raw = store.getPosState(SERVICE, currentKey(sourceChainId));
            if (raw != null) {
                return decode(raw);
            }
        } catch (BlockStoreException e) {
            throw new BridgeLightClientException("cannot read bridge light-client state", e);
        }
        BridgeLightClientState boot = bootstrap(params, sourceChainId);
        if (boot == null) {
            throw new BridgeLightClientException(
                    "no trusted bridge light-client state or bootstrap for " + sourceChainId);
        }
        return boot;
    }

    public static BridgeLightClientState storedOrNull(String sourceChainId, BlockStoreInterface store)
            throws BridgeLightClientException {
        try {
            byte[] raw = store.getPosState(SERVICE, currentKey(sourceChainId));
            return raw == null ? null : decode(raw);
        } catch (BlockStoreException e) {
            throw new BridgeLightClientException("cannot read bridge light-client state", e);
        }
    }

    public static BridgeLightClientState history(String sourceChainId, long epoch,
            Sha256Hash checkpointHash, BlockStoreInterface store) throws BridgeLightClientException {
        try {
            byte[] raw = store.getPosState(SERVICE,
                    historyKey(sourceChainId, epoch, checkpointHash));
            return raw == null ? null : decode(raw);
        } catch (BlockStoreException e) {
            throw new BridgeLightClientException("cannot read bridge light-client history", e);
        }
    }

    /**
     * Verifies a certificate chain starting from the currently trusted state
     * and returns the resulting state without mutating storage. A stale chain
     * (starting before the stored checkpoint or not extending it) is rejected.
     */
    public static BridgeLightClientState verifyChain(String sourceChainId,
            List<BridgeCheckpointCertificate> certificates, NetworkParameters params,
            BlockStoreInterface store) throws BridgeLightClientException {
        BridgeLightClientState current = current(sourceChainId, params, store);
        if (certificates == null || certificates.isEmpty()) {
            return current;
        }
        BridgeCheckpointCertificate first = certificates.get(0);
        if (first == null) {
            throw new BridgeLightClientException("null bridge checkpoint certificate");
        }
        if (!sourceChainId.equals(first.getChainId())) {
            throw new BridgeLightClientException(
                    "certificate source chain " + first.getChainId()
                            + " does not match " + sourceChainId);
        }
        BridgeLightClientState start = null;
        if (first.getPreviousEpoch() == current.getEpoch()
                && first.getPreviousCheckpointHash().equals(current.getCheckpointHash())) {
            start = current;
        } else {
            start = history(sourceChainId, first.getPreviousEpoch(),
                    first.getPreviousCheckpointHash(), store);
            if (start == null) {
                BridgeLightClientState boot = bootstrap(params, sourceChainId);
                if (boot != null && boot.getEpoch() == first.getPreviousEpoch()
                        && boot.getCheckpointHash().equals(first.getPreviousCheckpointHash())) {
                    start = boot;
                }
            }
            if (start == null) {
                throw new BridgeLightClientException(
                        "certificate chain does not start from a trusted checkpoint "
                                + first.getPreviousEpoch() + ":" + first.getPreviousCheckpointHash());
            }
        }
        BridgeLightClientState cursor = start;
        for (BridgeCheckpointCertificate cert : certificates) {
            cursor = BridgeCheckpointVerifier.advance(cursor, cert);
        }
        return cursor;
    }

    /**
     * Verifies that the proof reaches the exact expected checkpoint. An empty
     * certificate chain is valid only when the expected checkpoint is already
     * a trusted state (current, genesis bootstrap, or verified history), so a
     * stale proof remains valid on a node whose state has since advanced.
     */
    public static BridgeLightClientState verifyChainTo(String sourceChainId,
            List<BridgeCheckpointCertificate> certificates, long expectedEpoch,
            Sha256Hash expectedCheckpoint, Sha256Hash expectedRoot, NetworkParameters params,
            BlockStoreInterface store) throws BridgeLightClientException {
        if (expectedEpoch < 0 || expectedCheckpoint == null) {
            throw new BridgeLightClientException("invalid expected bridge checkpoint");
        }
        if (certificates == null || certificates.isEmpty()) {
            BridgeLightClientState current = current(sourceChainId, params, store);
            if (current.getEpoch() == expectedEpoch
                    && current.getCheckpointHash().equals(expectedCheckpoint)) {
                return current;
            }
            BridgeLightClientState boot = bootstrap(params, sourceChainId);
            if (boot != null && boot.getEpoch() == expectedEpoch
                    && boot.getCheckpointHash().equals(expectedCheckpoint)) {
                return boot;
            }
            BridgeLightClientState history = history(sourceChainId, expectedEpoch,
                    expectedCheckpoint, store);
            if (history != null) {
                return history;
            }
            throw new BridgeLightClientException(
                    "empty certificate chain does not match any trusted checkpoint");
        }
        BridgeLightClientState target = verifyChain(sourceChainId, certificates, params, store);
        if (target.getEpoch() != expectedEpoch
                || !target.getCheckpointHash().equals(expectedCheckpoint)) {
            throw new BridgeLightClientException(
                    "certificate chain target does not match the expected checkpoint");
        }
        if (expectedRoot != null && !Sha256Hash.ZERO_HASH.equals(expectedRoot)
                && !target.getConfirmedBlocksRoot().equals(expectedRoot)) {
            throw new BridgeLightClientException(
                    "certificate chain target does not match the confirmed-block root");
        }
        return target;
    }

    /**
     * Applies a verified target state on anchor confirmation. The previous
     * state and target state are journaled keyed by the confirming anchor
     * block so a reorg restores exactly the prior state.
     */
    public static void apply(String sourceChainId, BridgeLightClientState target,
            Sha256Hash anchorBlockHash, BlockStoreInterface store) throws BridgeLightClientException {
        if (sourceChainId == null || target == null || anchorBlockHash == null || store == null) {
            throw new BridgeLightClientException("missing bridge light-client apply context");
        }
        if (!sourceChainId.equals(target.getChainId())) {
            throw new BridgeLightClientException("target chain does not match source chain");
        }
        try {
            byte[] previousRaw = store.getPosState(SERVICE, currentKey(sourceChainId));
            BridgeLightClientState previous = previousRaw == null ? null : decode(previousRaw);
            if (previous != null) {
                if (target.getEpoch() < previous.getEpoch()) {
                    throw new BridgeLightClientException(
                            "refusing to roll bridge light-client state backwards");
                }
                if (target.getEpoch() == previous.getEpoch()
                        && !target.getCheckpointHash().equals(previous.getCheckpointHash())) {
                    throw new BridgeLightClientException(
                            "refusing to switch bridge checkpoint at the same epoch");
                }
                if (target.getEpoch() == previous.getEpoch()
                        && target.getCheckpointHash().equals(previous.getCheckpointHash())
                        && target.getConfirmedBlocksRoot().equals(previous.getConfirmedBlocksRoot())) {
                    // Re-confirmation of the state already active: keep any
                    // existing rollback journal intact and do not add a no-op
                    // transition that rollback would have to undo.
                    return;
                }
            }
            byte[] targetRaw = encode(target);
            String journalKey = appliedKey(sourceChainId, anchorBlockHash);
            byte[] existingMarker = store.getPosState(SERVICE, journalKey);
            Journal journal;
            if (existingMarker == null) {
                journal = new Journal(sourceChainId,
                        new ArrayList<>(List.of(new Transition(previousRaw, targetRaw))));
            } else {
                journal = decodeJournal(existingMarker);
                if (!sourceChainId.equals(journal.sourceChainId)) {
                    throw new BridgeLightClientException(
                            "bridge light-client journal chain mismatch");
                }
                journal.transitions.add(new Transition(previousRaw, targetRaw));
            }
            store.savePosState(SERVICE, journalKey, encodeJournal(journal));
            store.savePosState(SERVICE, currentKey(sourceChainId), targetRaw);
            store.savePosState(SERVICE,
                    historyKey(sourceChainId, target.getEpoch(), target.getCheckpointHash()),
                    targetRaw);
        } catch (BlockStoreException e) {
            throw new BridgeLightClientException("cannot persist bridge light-client state", e);
        }
    }

    /**
     * Restores every state journaled by {@link #apply} for this source chain
     * and anchor block on a reorg, in reverse transition order.
     */
    public static void rollback(String sourceChainId, Sha256Hash anchorBlockHash,
            BlockStoreInterface store)
            throws BridgeLightClientException {
        if (sourceChainId == null || anchorBlockHash == null || store == null) {
            return;
        }
        try {
            String appliedKey = appliedKey(sourceChainId, anchorBlockHash);
            byte[] marker = store.getPosState(SERVICE, appliedKey);
            if (marker == null) {
                return;
            }
            Journal journal = decodeJournal(marker);
            if (!sourceChainId.equals(journal.sourceChainId)) {
                throw new BridgeLightClientException(
                        "bridge light-client journal chain mismatch");
            }
            for (int i = journal.transitions.size() - 1; i >= 0; i--) {
                Transition transition = journal.transitions.get(i);
                BridgeLightClientState target = decode(transition.targetRaw);
                store.deletePosState(SERVICE, historyKey(sourceChainId,
                        target.getEpoch(), target.getCheckpointHash()));
            }
            byte[] restore = journal.transitions.get(0).previousRaw;
            if (restore == null) {
                store.deletePosState(SERVICE, currentKey(sourceChainId));
            } else {
                store.savePosState(SERVICE, currentKey(sourceChainId), restore);
            }
            store.deletePosState(SERVICE, appliedKey);
        } catch (BlockStoreException e) {
            throw new BridgeLightClientException("cannot roll back bridge light-client state", e);
        }
    }

    public static byte[] encode(BridgeLightClientState state) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.writeInt(FORMAT_VERSION);
            writeString(out, state.getChainId());
            out.writeLong(state.getEpoch());
            out.write(state.getCheckpointHash().getBytes());
            out.write(state.getConfirmedBlocksRoot().getBytes());
            byte[] setBytes = state.getValidatorSet().toByteArray();
            out.writeInt(setBytes.length);
            out.write(setBytes);
            out.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("cannot encode bridge light-client state", e);
        }
    }

    public static BridgeLightClientState decode(byte[] raw) throws BridgeLightClientException {
        if (raw == null || raw.length == 0 || raw.length > MAX_STATE_BYTES) {
            throw new BridgeLightClientException("invalid bridge light-client state payload");
        }
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw));
            int version = in.readInt();
            if (version != FORMAT_VERSION) {
                throw new IOException("unsupported bridge state version " + version);
            }
            String chainId = readString(in);
            long epoch = in.readLong();
            byte[] checkpoint = new byte[Sha256Hash.LENGTH];
            in.readFully(checkpoint);
            byte[] root = new byte[Sha256Hash.LENGTH];
            in.readFully(root);
            int setLen = in.readInt();
            if (setLen <= 0 || setLen > MAX_STATE_BYTES || setLen > in.available()) {
                throw new IOException("invalid validator set length " + setLen);
            }
            byte[] setBytes = new byte[setLen];
            in.readFully(setBytes);
            if (in.available() != 0) {
                throw new IOException("trailing bytes in bridge state");
            }
            ValidatorSetSnapshot set = ValidatorSetSnapshot.parse(setBytes);
            return new BridgeLightClientState(chainId, epoch,
                    Sha256Hash.wrap(checkpoint), Sha256Hash.wrap(root), set);
        } catch (Exception e) {
            if (e instanceof BridgeLightClientException) {
                throw (BridgeLightClientException) e;
            }
            throw new BridgeLightClientException("malformed bridge light-client state", e);
        }
    }

    private static byte[] encodeJournal(Journal journal) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.writeInt(FORMAT_VERSION);
            writeString(out, journal.sourceChainId);
            out.writeInt(journal.transitions.size());
            for (Transition transition : journal.transitions) {
                writeNullable(out, transition.previousRaw);
                writeNullable(out, transition.targetRaw);
            }
            out.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("cannot encode bridge journal", e);
        }
    }

    private static Journal decodeJournal(byte[] marker) throws BridgeLightClientException {
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(marker));
            int version = in.readInt();
            if (version != FORMAT_VERSION) {
                throw new IOException("unsupported bridge journal version " + version);
            }
            String chainId = readString(in);
            int count = in.readInt();
            if (count <= 0 || count > 1024) {
                throw new IOException("invalid bridge journal transition count " + count);
            }
            List<Transition> transitions = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                byte[] previous = readNullable(in);
                byte[] target = readNullable(in);
                if (target == null) {
                    throw new IOException("missing bridge journal target state");
                }
                transitions.add(new Transition(previous, target));
            }
            if (in.available() != 0) {
                throw new IOException("trailing bytes in bridge journal");
            }
            return new Journal(chainId, transitions);
        } catch (Exception e) {
            if (e instanceof BridgeLightClientException) {
                throw (BridgeLightClientException) e;
            }
            throw new BridgeLightClientException("malformed bridge light-client journal", e);
        }
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String readString(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len <= 0 || len > 512) {
            throw new IOException("invalid string length");
        }
        byte[] bytes = new byte[len];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void writeNullable(DataOutputStream out, byte[] value) throws IOException {
        if (value == null) {
            out.writeInt(-1);
            return;
        }
        out.writeInt(value.length);
        out.write(value);
    }

    private static byte[] readNullable(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0) {
            if (len != -1) {
                throw new IOException("invalid nullable payload length " + len);
            }
            return null;
        }
        if (len == 0 || len > MAX_STATE_BYTES || len > in.available()) {
            throw new IOException("invalid bridge journal state length " + len);
        }
        byte[] value = new byte[len];
        in.readFully(value);
        return value;
    }

    private static final class Transition {
        final byte[] previousRaw;
        final byte[] targetRaw;

        Transition(byte[] previousRaw, byte[] targetRaw) {
            this.previousRaw = previousRaw;
            this.targetRaw = targetRaw;
        }
    }

    private static final class Journal {
        final String sourceChainId;
        final List<Transition> transitions;

        Journal(String sourceChainId, List<Transition> transitions) {
            this.sourceChainId = sourceChainId;
            this.transitions = transitions;
        }
    }
}
