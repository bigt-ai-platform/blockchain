package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.BridgeSigningRecord;
import net.bigtai.core.BridgeValidatorSetCommitment;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * Finding 4 (2026-12-25 bridge review) and F1 (2026-12-26 review):
 * {@code SlashingService.contradictsFinalizedCheckpoint} compares the canonical
 * boundary block's reward validator-set hash with the bridge evidence. A pruned
 * node no longer has the boundary block body, so the set hash must be
 * reconstructed from durable reward rows; an archive node and a fullpruned node
 * must reach the SAME verdict. Missing durable data defers, and a present body
 * with no commitment is a deterministic invalid boundary (never a deferral).
 */
class SlashingBoundaryBodyPruningTest {

    private static byte[] cumulativeSnapshot(List<Sha256Hash> hashes) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(1);
        out.writeInt(hashes == null ? 0 : hashes.size());
        if (hashes != null) {
            for (Sha256Hash hash : hashes) {
                out.write(hash.getBytes());
            }
        }
        out.flush();
        return bytes.toByteArray();
    }

    private static BridgeSigningRecord record(PQKey key, String chainId, long previousEpoch,
            Sha256Hash previousCheckpoint, long epoch, Sha256Hash checkpoint,
            Sha256Hash validatorSetHash, Sha256Hash root) {
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest(chainId, previousEpoch,
                previousCheckpoint, epoch, checkpoint, validatorSetHash, root);
        BridgeSigningRecord r = new BridgeSigningRecord();
        r.setChainId(chainId);
        r.setPreviousEpoch(previousEpoch);
        r.setPreviousCheckpoint(previousCheckpoint.toString());
        r.setEpoch(epoch);
        r.setCheckpoint(checkpoint.toString());
        r.setValidatorSetHash(validatorSetHash.toString());
        r.setConfirmedBlocksRoot(root.toString());
        r.setSignerPubkey(Utils.HEX.encode(key.getPubKey()));
        r.setSignature(Utils.HEX.encode(key.sign(digest).serialize()));
        return r;
    }

    private static final class Fixture {
        final NetworkParameters params;
        final PQKey key = PQKey.createNew();
        final Sha256Hash canonical;
        final Sha256Hash canonicalRoot;
        final Sha256Hash canonicalSetHash;
        final Block canonicalBlock;
        final BridgeSigningRecord matchingRecord;
        final BridgeSigningRecord wrongSetHashRecord;
        final CasperService.ChainFinalityAnchor anchor;
        final Map<String, byte[]> pos = new HashMap<>();
        final List<StakeRecord> active;
        final Sha256Hash prevRewardHash;

        Fixture() {
            this(true, true);
        }

        /**
         * @param commitSetHash whether the canonical boundary body carries a
         *        validator-set commitment (false models a deterministic invalid
         *        boundary on a light-client chain)
         * @param durableRows whether the durable txreward parent row exists
         */
        Fixture(boolean commitSetHash, boolean durableRows) {
            try {
                TestParams p = new TestParams();
                p.setBridgeLightClientEnabled(true);
                params = p;
                long slots = params.getSlotsPerEpoch();
                PQKey validator = PQKey.createNew();
                StakeRecord stake = new StakeRecord(validator.getPubKey(),
                        BigInteger.valueOf(1_000L), validator.getPubKeyHash());
                stake.setActivatedEpoch(0L);
                active = List.of(stake);
                canonicalSetHash = BridgeValidatorSetCommitment.hashStakeRecords(active);
                prevRewardHash = durableRows
                        ? Sha256Hash.of("prev-reward".getBytes()) : null;
                canonicalBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH,
                        Sha256Hash.ZERO_HASH, BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
                Transaction rewardTx = new Transaction(params);
                rewardTx.setDataClassName("RewardInfo");
                RewardInfo rewardInfo = new RewardInfo(Sha256Hash.ZERO_HASH,
                        new HashSet<>(), 1L * slots);
                if (commitSetHash) {
                    rewardInfo.setValidatorSetHash(canonicalSetHash);
                }
                rewardTx.setData(rewardInfo.toByteArray());
                canonicalBlock.addTransaction(rewardTx);
                canonicalBlock.invalidateTransactionHashes();
                canonical = canonicalBlock.getHash();
                canonicalRoot = MerkleProof.computeRoot(List.of(canonical));
                pos.put("bridge_confirm\u0000cs2|" + Utils.HEX.encode(canonical.getBytes()),
                        cumulativeSnapshot(List.of()));
                matchingRecord = record(key, params.getChainId(), 0,
                        Sha256Hash.of("prev".getBytes()), 1, canonical, canonicalSetHash,
                        canonicalRoot);
                wrongSetHashRecord = record(key, params.getChainId(), 0,
                        Sha256Hash.of("prev".getBytes()), 1, canonical,
                        Sha256Hash.of("claimed-wrong-validator-set".getBytes()),
                        canonicalRoot);
                anchor = new CasperService.ChainFinalityAnchor(1L, canonical, 1L * slots);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        /** {@code blockBody == null} models a pruned node that dropped the boundary body. */
        BlockStoreInterface store(Block blockBody) {
            return (BlockStoreInterface) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                    (proxy, method, args) -> {
                        String name = method.getName();
                        if ("get".equals(name)) {
                            return blockBody != null && args != null && args.length >= 1
                                    && canonical.equals(args[0]) ? blockBody : null;
                        }
                        if ("getPosState".equals(name)) {
                            return pos.get(args[0] + "\u0000" + args[1]);
                        }
                        if ("getRewardPrevBlockHash".equals(name)) {
                            return canonical.equals(args[0]) ? prevRewardHash : null;
                        }
                        if ("getActiveStakeDepositsOnAncestryAtPosition".equals(name)) {
                            return active;
                        }
                        if ("getPosStateByServicePrefix".equals(name)) {
                            return new HashMap<String, byte[]>();
                        }
                        if ("getPosStateKeysByServicePrefix".equals(name)) {
                            return new java.util.HashSet<String>();
                        }
                        if (method.getReturnType() == boolean.class) {
                            return false;
                        }
                        if (method.getReturnType() == long.class) {
                            return -1L;
                        }
                        if (method.getReturnType() == int.class) {
                            return 0;
                        }
                        return null;
                    });
        }
    }

    @Test
    void archiveAndPrunedStoresAgreeOnWrongValidatorSetHash() {
        Fixture f = new Fixture(true, true);
        boolean archive = SlashingService.contradictsFinalizedCheckpoint(
                f.wrongSetHashRecord, f.anchor, f.store(f.canonicalBlock), f.params);
        assertTrue(archive, "archive node with the boundary body sees the validator-set mismatch");

        boolean pruned = SlashingService.contradictsFinalizedCheckpoint(
                f.wrongSetHashRecord, f.anchor, f.store(null), f.params);
        assertTrue(pruned,
                "F1: a pruned node reconstructs the canonical set hash from durable rows and "
                        + "must not silently judge the same proof not slashable");
    }

    @Test
    void archiveAndPrunedStoresAgreeThatMatchingSetHashIsNotSlashable() {
        Fixture f = new Fixture(true, true);
        assertFalse(SlashingService.contradictsFinalizedCheckpoint(
                f.matchingRecord, f.anchor, f.store(f.canonicalBlock), f.params));
        assertFalse(SlashingService.contradictsFinalizedCheckpoint(
                f.matchingRecord, f.anchor, f.store(null), f.params));
    }

    @Test
    void prunedStoreWithoutDurableRowsDefersInsteadOfReturningNotSlashable() {
        Fixture f = new Fixture(true, false);
        assertThrows(TransientCheckException.class,
                () -> SlashingService.contradictsFinalizedCheckpoint(
                        f.wrongSetHashRecord, f.anchor, f.store(null), f.params),
                "missing durable chain data must defer, never return not-conflicting");
    }

    @Test
    void presentBodyWithoutCommitmentIsDeterministicNotDeferrable() {
        // F5: on a light-client chain a present body with no committed hash is
        // a deterministic invalid boundary; without durable rows it must not
        // throw TransientCheckException and pin the slashing block forever.
        Fixture f = new Fixture(false, false);
        boolean verdict = SlashingService.contradictsFinalizedCheckpoint(
                f.matchingRecord, f.anchor, f.store(f.canonicalBlock), f.params);
        assertFalse(verdict,
                "a boundary with no commitment cannot be contradicted; the verdict is deterministic");
    }
}
