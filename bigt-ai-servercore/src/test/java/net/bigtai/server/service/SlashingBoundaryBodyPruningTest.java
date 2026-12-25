package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.BridgeSigningRecord;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * Finding 4 (2026-12-25 bridge review): {@code SlashingService}
 * {@code contradictsFinalizedCheckpoint} compares the canonical boundary
 * block's reward validator-set hash with the bridge evidence. If a pruned node
 * no longer has the boundary block body, that check is silently skipped and the
 * proof is judged NOT slashable, while an archive node with the same proof
 * judges it slashable. This class constructs two minimal stores that differ
 * ONLY in whether {@code get(canonicalBoundary)} returns the block body and
 * compares the verdict for the same signed record.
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
        final NetworkParameters params = new TestParams();
        final PQKey key = PQKey.createNew();
        final Sha256Hash canonical;
        final Sha256Hash canonicalRoot;
        final Block canonicalBlock;
        final BridgeSigningRecord record;
        final CasperService.ChainFinalityAnchor anchor;
        final Map<String, byte[]> pos = new HashMap<>();

        Fixture() {
            try {
                long slots = params.getSlotsPerEpoch();
                canonicalBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH,
                        Sha256Hash.ZERO_HASH, BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
                Transaction rewardTx = new Transaction(params);
                rewardTx.setDataClassName("RewardInfo");
                RewardInfo rewardInfo = new RewardInfo(Sha256Hash.ZERO_HASH,
                        new HashSet<>(), 1L * slots);
                rewardInfo.setValidatorSetHash(
                        Sha256Hash.of("canonical-validator-set".getBytes()));
                rewardTx.setData(rewardInfo.toByteArray());
                canonicalBlock.addTransaction(rewardTx);
                canonicalBlock.invalidateTransactionHashes();
                canonical = canonicalBlock.getHash();
                canonicalRoot = MerkleProof.computeRoot(List.of(canonical));
                pos.put("bridge_confirm\u0000cs2|" + Utils.HEX.encode(canonical.getBytes()),
                        cumulativeSnapshot(List.of()));
                Sha256Hash claimedSet = Sha256Hash.of("claimed-validator-set".getBytes());
                record = record(key, params.getChainId(), 0,
                        Sha256Hash.of("prev".getBytes()), 1, canonical, claimedSet,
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
    void archiveStoreWithBoundaryBodyJudgesValidatorSetMismatchSlashable() {
        Fixture f = new Fixture();
        boolean verdict = SlashingService.contradictsFinalizedCheckpoint(
                f.record, f.anchor, f.store(f.canonicalBlock), f.params);
        assertTrue(verdict,
                "archive node with the boundary body sees the validator-set mismatch");
    }

    @Disabled("Finding 4 (2026-12-25 bridge review): reproduced divergence. "
            + "SlashingService.java:712-727 skips the validator-set check when "
            + "store.get(canonicalBoundary) is null, so a pruned store returns false "
            + "(not slashable) while an archive store returns true for the same proof. "
            + "Disabled because production/consensus code is intentionally unchanged; "
            + "enable once missing boundary bodies defer or are derived consistently.")
    @Test
    void prunedStoreWithoutBoundaryBodyMustNotJudgeSameProofNotSlashable() {
        Fixture f = new Fixture();
        boolean archive = SlashingService.contradictsFinalizedCheckpoint(
                f.record, f.anchor, f.store(f.canonicalBlock), f.params);
        assertTrue(archive, "archive verdict for the fixture");

        boolean pruned;
        try {
            pruned = SlashingService.contradictsFinalizedCheckpoint(
                    f.record, f.anchor, f.store(null), f.params);
        } catch (TransientCheckException defer) {
            // Acceptable fix: defer until the boundary body is available.
            return;
        }
        assertTrue(pruned,
                "a pruned node missing the boundary body must not silently judge the "
                        + "same proof not slashable (archive=true)");
    }
}
