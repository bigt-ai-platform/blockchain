package net.bigtai.bridge.lightclient;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockMerkleProof;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.PQScriptUtils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.BridgeLightClientCommitments;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * Builds bridge checkpoint certificates and lock inclusion proof bundles from
 * local chain data. The output is self-contained; the receiver verifies it
 * against its own light-client state without consulting this node.
 */
public final class BridgeProofService {

    private static final int MAX_CERTIFICATES = 256;

    private BridgeProofService() {
    }

    public static List<StakeRecord> genesisActiveValidators(BlockStoreInterface store,
            NetworkParameters params) throws Exception {
        if (store == null || params == null) {
            return List.of();
        }
        Sha256Hash genesis = BridgeLightClientCommitments.genesisCheckpointHash(store, params);
        if (genesis == null) {
            return List.of();
        }
        List<StakeRecord> active = store.getActiveStakeDepositsOnAncestryAtPosition(0,
                genesis, 0L);
        if (active == null || active.isEmpty()) {
            active = store.getActiveStakeDepositsOnAncestryAtPosition(0, genesis, -1L);
        }
        return active == null ? List.of() : active;
    }

    /** Genesis-fixed bootstrap specification for a receiver's trusted state. */
    public static String buildBootstrapSpec(String sourceChainId, NetworkParameters params,
            BlockStoreInterface store) throws Exception {
        Sha256Hash genesis = BridgeLightClientCommitments.genesisCheckpointHash(store, params);
        List<StakeRecord> active = genesisActiveValidators(store, params);
        if (genesis == null || active == null || active.isEmpty()) {
            throw new BridgeLightClientException(
                    "cannot derive genesis validator set for bridge bootstrap");
        }
        ValidatorSetSnapshot snapshot = ValidatorSetSnapshot.fromStakeRecords(active);
        return "0:" + genesis.toString() + ":" + Utils.HEX.encode(snapshot.toByteArray());
    }

    private static ValidatorSetSnapshot previousSetFor(String sourceChainId, long targetEpoch,
            NetworkParameters params, BlockStoreInterface store) throws Exception {
        if (targetEpoch <= 0) {
            throw new BridgeLightClientException("checkpoint epoch must be positive");
        }
        if (targetEpoch == 1) {
            List<StakeRecord> active = genesisActiveValidators(store, params);
            if (active.isEmpty()) {
                throw new BridgeLightClientException("no genesis validator set available");
            }
            return ValidatorSetSnapshot.fromStakeRecords(active);
        }
        BridgeLightClientCommitments.CheckpointFields previous =
                BridgeLightClientCommitments.fieldsForBoundary(store, params,
                        targetEpoch - 1, null);
        if (previous == null || previous.getActiveValidators() == null
                || previous.getActiveValidators().isEmpty()) {
            throw new BridgeLightClientException(
                    "previous checkpoint validator set is unavailable for epoch " + targetEpoch);
        }
        return ValidatorSetSnapshot.fromStakeRecords(previous.getActiveValidators());
    }

    /**
     * Builds one transition certificate from persisted signed attestations.
     * Only signers in the previous checkpoint's validator set are included, and
     * the certificate must already satisfy the strict supermajority rule.
     */
    public static BridgeCheckpointCertificate buildCertificate(String sourceChainId, long epoch,
            NetworkParameters params, BlockStoreInterface store) throws Exception {
        if (sourceChainId == null || sourceChainId.isEmpty() || params == null || store == null) {
            throw new BridgeLightClientException("missing certificate build context");
        }
        BridgeLightClientCommitments.CheckpointFields fields =
                BridgeLightClientCommitments.fieldsForBoundary(store, params, epoch, null);
        if (fields == null) {
            throw new BridgeLightClientException(
                    "checkpoint fields unavailable at epoch " + epoch);
        }
        ValidatorSetSnapshot nextSet = ValidatorSetSnapshot.fromStakeRecords(
                fields.getActiveValidators());
        if (!nextSet.getHash().equals(fields.getValidatorSetHash())) {
            throw new BridgeLightClientException(
                    "checkpoint validator set hash mismatch at epoch " + epoch);
        }
        ValidatorSetSnapshot previousSet = previousSetFor(sourceChainId, epoch, params, store);
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest(sourceChainId,
                fields.getPreviousEpoch(), fields.getPreviousCheckpoint(), epoch,
                fields.getCheckpointBlock(), fields.getValidatorSetHash(),
                fields.getConfirmedBlocksRoot());
        Map<String, byte[]> persisted;
        try {
            persisted = store.getPosStateByServicePrefix("attestation", "att_");
        } catch (Exception e) {
            throw new BridgeLightClientException("cannot read persisted attestations", e);
        }
        List<BridgeCheckpointCertificate.Signature> signatures = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (persisted != null) {
            for (Map.Entry<String, byte[]> entry : persisted.entrySet()) {
                AttestationData att;
                try {
                    att = Json.jsonmapper().readValue(entry.getValue(), AttestationData.class);
                } catch (Exception bad) {
                    continue;
                }
                if (att == null || att.getTargetEpoch() != epoch
                        || att.getTargetCheckpoint() == null
                        || !fields.getCheckpointBlock().equals(att.getTargetCheckpoint())
                        || att.getValidatorPubkey() == null) {
                    continue;
                }
                byte[] sig = att.getBridgeCheckpointSignature();
                if (sig == null || sig.length == 0) {
                    continue;
                }
                String pubHex = Utils.HEX.encode(att.getValidatorPubkey());
                if (seen.contains(pubHex) || previousSet.find(att.getValidatorPubkey()) == null) {
                    continue;
                }
                if (!PQScriptUtils.verifyPQ(att.getValidatorPubkey(), sig, digest)) {
                    continue;
                }
                if (seen.add(pubHex)) {
                    signatures.add(new BridgeCheckpointCertificate.Signature(
                            att.getValidatorPubkey(), sig));
                }
            }
        }
        if (signatures.size() > BridgeCheckpointCertificate.MAX_SIGNATURES) {
            signatures = new ArrayList<>(signatures.subList(0,
                    BridgeCheckpointCertificate.MAX_SIGNATURES));
        }
        if (signatures.isEmpty()) {
            throw new BridgeLightClientException(
                    "no valid bridge checkpoint signatures for epoch " + epoch);
        }
        BridgeCheckpointCertificate cert = new BridgeCheckpointCertificate(sourceChainId,
                fields.getPreviousEpoch(), fields.getPreviousCheckpoint(), epoch,
                fields.getCheckpointBlock(), fields.getValidatorSetHash(),
                fields.getConfirmedBlocksRoot(), nextSet, signatures);
        // Enforce the exact verifier rule here too: never emit a certificate
        // that a receiver would reject for missing supermajority.
        BigInteger signed = BigInteger.ZERO;
        for (BridgeCheckpointCertificate.Signature s : signatures) {
            ValidatorSetSnapshot.Validator v = previousSet.find(s.getValidatorPubkey());
            if (v != null) {
                signed = signed.add(v.getWeight());
            }
        }
        if (!previousSet.hasSupermajority(signed)) {
            throw new BridgeLightClientException(
                    "insufficient bridge checkpoint signatures at epoch " + epoch
                            + " (signed=" + signed + " total=" + previousSet.getTotalWeight() + ")");
        }
        return cert;
    }

    /** Builds the sequential certificate chain from {@code fromEpoch + 1} to targetEpoch. */
    public static List<BridgeCheckpointCertificate> buildCertificateChain(String sourceChainId,
            long fromEpoch, Sha256Hash fromCheckpoint, long targetEpoch, NetworkParameters params,
            BlockStoreInterface store) throws Exception {
        if (sourceChainId == null || params == null || store == null) {
            throw new BridgeLightClientException("missing certificate chain context");
        }
        if (fromEpoch < 0 || targetEpoch < fromEpoch) {
            throw new BridgeLightClientException("invalid certificate chain epoch range");
        }
        if (targetEpoch - fromEpoch > MAX_CERTIFICATES) {
            throw new BridgeLightClientException(
                    "bridge certificate chain exceeds " + MAX_CERTIFICATES + " epochs");
        }
        List<BridgeCheckpointCertificate> chain = new ArrayList<>();
        if (targetEpoch == fromEpoch) {
            BridgeLightClientCommitments.CheckpointFields current =
                    fromEpoch == 0 ? null
                            : BridgeLightClientCommitments.fieldsForBoundary(store, params,
                                    fromEpoch, null);
            Sha256Hash expected = fromEpoch == 0
                    ? BridgeLightClientCommitments.genesisCheckpointHash(store, params)
                    : current == null ? null : current.getCheckpointBlock();
            if (fromCheckpoint == null || expected == null
                    || !fromCheckpoint.equals(expected)) {
                throw new BridgeLightClientException(
                        "trusted checkpoint does not match target epoch " + targetEpoch);
            }
            return chain;
        }
        for (long epoch = fromEpoch + 1; epoch <= targetEpoch; epoch++) {
            BridgeCheckpointCertificate cert = buildCertificate(sourceChainId, epoch,
                    params, store);
            if (epoch == fromEpoch + 1 && fromCheckpoint != null
                    && !fromCheckpoint.equals(cert.getPreviousCheckpointHash())) {
                throw new BridgeLightClientException(
                        "trusted checkpoint does not match first certificate");
            }
            chain.add(cert);
        }
        return chain;
    }

    /**
     * Builds a self-contained proof for one L0 lock block. The block must be
     * included in the confirmed-block root of the target checkpoint.
     */
    public static BridgeProofBundle buildProofBundle(String sourceChainId, long fromEpoch,
            Sha256Hash fromCheckpoint, long targetEpoch, Sha256Hash lockBlockHash,
            int transactionIndex, NetworkParameters params, BlockStoreInterface store)
            throws Exception {
        if (lockBlockHash == null || transactionIndex < 0) {
            throw new BridgeLightClientException("invalid lock block proof request");
        }
        BridgeLightClientCommitments.CheckpointFields fields =
                BridgeLightClientCommitments.fieldsForBoundary(store, params, targetEpoch, null);
        if (fields == null) {
            throw new BridgeLightClientException(
                    "target bridge checkpoint unavailable at epoch " + targetEpoch);
        }
        List<BridgeCheckpointCertificate> certificates = buildCertificateChain(sourceChainId,
                fromEpoch, fromCheckpoint, targetEpoch, params, store);
        Block block = store.get(lockBlockHash);
        if (block == null || block.getTransactions() == null
                || transactionIndex >= block.getTransactions().size()) {
            throw new BridgeLightClientException(
                    "lock block/transaction unavailable: " + lockBlockHash);
        }
        Sha256Hash blockHash = block.getHash();
        List<Sha256Hash> confirmedHashes = BridgeLightClientCommitments.confirmedBlocksAt(
                store, fields.getCheckpointBlock(), fields.getEpoch() * params.getSlotsPerEpoch());
        if (!fields.getConfirmedBlocksRoot().equals(
                MerkleProof.computeRoot(confirmedHashes))) {
            throw new BridgeLightClientException(
                    "checkpoint confirmed-block list does not match its committed root");
        }
        MerkleProof blockProof;
        try {
            blockProof = MerkleProof.buildProofFor(confirmedHashes, blockHash);
        } catch (Exception missing) {
            throw new BridgeLightClientException(
                    "lock block is not in the checkpoint confirmed-block root: " + blockHash);
        }
        List<Sha256Hash> leaves = new ArrayList<>();
        for (Transaction tx : block.getTransactions()) {
            leaves.add(tx.getWitnessHash());
        }
        BlockMerkleProof txProof = BlockMerkleProof.build(leaves, transactionIndex);
        return new BridgeProofBundle(sourceChainId, targetEpoch,
                fields.getCheckpointBlock(), fields.getConfirmedBlocksRoot(), certificates,
                block.bitcoinSerialize(), transactionIndex, txProof, blockProof);
    }
}
