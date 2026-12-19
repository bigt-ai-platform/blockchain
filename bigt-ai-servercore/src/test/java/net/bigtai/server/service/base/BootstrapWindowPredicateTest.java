package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.AttestationSigner;
import net.bigtai.server.service.CasperService;
import net.bigtai.store.BlockStoreInterface;

/**
 * F-05 (2026-11-29 review): the bootstrap election window was held open by
 * {@code serverConfiguration.getPeerFinalizedChainLength()}, which is the MAX of
 * every peer's advertised claim. One peer could therefore disable strict
 * proposer election indefinitely. The gated predicate uses only this node's own
 * chain-derived finality lag.
 *
 * <p>N3 (2026-11-30 review): the window must also be a function of the BEACON's
 * ancestry, not this node's scalar {@code randao/fsep} marker or its shared
 * {@code validators_<epoch>} row. Two nodes with different markers and different
 * shared rows must reach the same verdict for the same beacon.
 */
class BootstrapWindowPredicateTest {

    @AfterEach
    void clearGate() {
    }

    @Test
    void chainDerivedConvergenceIsPeerIndependent() {
        assertFalse(ServiceBaseCheck.finalizedSeedConvergedOnChain(0, 100, 4),
                "no finalized seed yet");
        assertTrue(ServiceBaseCheck.finalizedSeedConvergedOnChain(5, 7, 4));
        assertTrue(ServiceBaseCheck.finalizedSeedConvergedOnChain(5, 9, 4));
        assertFalse(ServiceBaseCheck.finalizedSeedConvergedOnChain(5, 10, 4),
                "finality is too far behind the confirmed tip");
        assertFalse(ServiceBaseCheck.finalizedSeedConvergedOnChain(-1, 10, 4));
    }

    /**
     * H-11 (phase-2 review): the bootstrap window may only CLOSE, never open
     * again because this node's chain epoch moved backwards. The old symmetric
     * {@code chainEpoch - fsep <= lag} test also accepted a finalized epoch that
     * is AHEAD of this node's anchor (negative difference), so a reorg or a
     * stale/foreign marker could close the window on a branch that has not
     * reached that finality.
     */
    @Test
    void aFinalizedEpochAheadOfTheAnchorDoesNotCloseTheWindow() {
        assertFalse(ServiceBaseCheck.finalizedSeedConvergedOnChain(10, 3, 4),
                "finality ahead of this branch's chain epoch must keep the window open");
    }

    /**
     * Second-review finding: the pure helper was tested, but nothing drove the
     * live predicate with G5 active and a hostile peer claim. A regression that
     * moved the gate check below the peer read (or dropped the early return)
     * would have passed every existing test.
     */
    @Test
    void bootstrapWindowIgnoresAnEnormousPeerFinalizedChainlength() throws Exception {
        NetworkParameters params = TestParams.get();
        ServerConfiguration config = mock(ServerConfiguration.class);
        when(config.getPeerFinalizedChainLength()).thenReturn(Long.MAX_VALUE);
        ServiceBaseCheck check = new ServiceBaseCheck(config, params, null, null);
        org.mockito.Mockito.clearInvocations(config);

        // No block: the gate branch still keeps the window open (no boundary),
        // but it must never consult the peer hint.
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        assertTrue(check.bootstrapWindow(store, 3L, 5L * params.getSlotsPerEpoch(), null));
        verify(config, never()).getPeerFinalizedChainLength();
    }

    /**
     * N3 (2026-11-30 review): node A and node B judge the SAME beacon. Their
     * local {@code randao/fsep} values differ (1 vs 4) and their shared
     * {@code validators_<epoch>} rows differ (empty vs a bogus set). Their
     * persisted finalized checkpoint row is identical and on the beacon's
     * ancestry, so the verdict must be identical. The legacy code returned
     * "open" on A (empty shared row) and "closed" on B (non-empty row).
     */
    @Test
    void differentFsepAndDifferentSnapshotRowsStillReachTheSameVerdict() throws Exception {
        NetworkParameters params = TestParams.get();
        long spe = params.getSlotsPerEpoch();
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null, null);

        Block genesis = UtilGeneseBlock.createGenesis(params);
        // The chain carries the votes that finalize epochs 1 and 2: epoch 1
        // (target b1, source genesis) and epoch 2 (target b2, source b1). These
        // embedded attestations ARE the chain fact the predicate must read.
        PQKey voterKey = PQKey.createNew();
        byte[] voter = voterKey.getPubKey();
        net.bigtai.core.ValidatorPubkeyIndex.register(voter);
        Block b1 = beacon(genesis, 1 * spe, 1 * spe, 1);
        Block b2 = beacon(b1, 2 * spe, 2 * spe, 2);
        List<AttestationData> chainVotes = new ArrayList<>();
        chainVotes.add(vote(voterKey, 1, genesis.getHash(), b1.getHash()));
        chainVotes.add(vote(voterKey, 2, b1.getHash(), b2.getHash()));
        Block b3 = beacon(b2, 3 * spe, 3 * spe, 3, chainVotes);
        Block b4 = beacon(b3, 4 * spe, 4 * spe, 4);
        Block child = beacon(b4, 5 * spe, 5 * spe, 5);

        Map<Sha256Hash, Block> ancestry = new HashMap<>();
        ancestry.put(genesis.getHash(), genesis);
        ancestry.put(b1.getHash(), b1);
        ancestry.put(b2.getHash(), b2);
        ancestry.put(b3.getHash(), b3);
        ancestry.put(b4.getHash(), b4);

        // The nodes disagree on the persisted ckpt rows: A holds a valid
        // finalized epoch 2 row, B holds only a dead sibling at epoch 4. A
        // predicate that reads ckpt_ (the previous implementation) therefore
        // returned "closed" on A and "open" on B for the SAME beacon.
        Map<String, byte[]> posA = new HashMap<>();
        posA.put("casper/ckpt_2", (b2.getHash().toString() + ",true,true")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Map<String, byte[]> posB = new HashMap<>();
        posB.put("casper/ckpt_4", (Sha256Hash.of(new byte[] { 0x44 }).toString() + ",true,true")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));

        AncestryStore nodeA = new AncestryStore(params, ancestry, posA,
                "1".getBytes(java.nio.charset.StandardCharsets.UTF_8), new byte[0], voter);
        AncestryStore nodeB = new AncestryStore(params, ancestry, posB,
                "4".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                "aa:100000000000::".getBytes(java.nio.charset.StandardCharsets.UTF_8), voter);

        long sourceEpoch = 3;
        // Evidence that the OLD inputs diverge: the shared epoch rows and the
        // local fsep markers differ. A predicate that reads either would return
        // different verdicts for this one beacon (the old implementation did).
        java.util.List<StakeRecord> sharedA = net.bigtai.server.service.SlotService
                .getValidatorSnapshot(sourceEpoch, nodeA.proxy());
        java.util.List<StakeRecord> sharedB = net.bigtai.server.service.SlotService
                .getValidatorSnapshot(sourceEpoch, nodeB.proxy());
        assertTrue(sharedA == null || sharedA.isEmpty(), "node A's shared row is empty");
        assertTrue(sharedB != null && !sharedB.isEmpty(), "node B's shared row is non-empty");
        assertEquals("1", new String(nodeA.fsep, java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("4", new String(nodeB.fsep, java.nio.charset.StandardCharsets.UTF_8));

        boolean a = check.bootstrapWindow(nodeA.proxy(), sourceEpoch, 5 * spe, child);
        boolean b = check.bootstrapWindow(nodeB.proxy(), sourceEpoch, 5 * spe, child);

        assertFalse(a, "a finalized checkpoint on the ancestry closes the window on node A");
        assertFalse(b, "a finalized checkpoint on the ancestry closes the window on node B");
        assertEquals(a, b, "local fsep / shared snapshot rows must not decide the beacon's verdict");
    }

    /**
     * 2026-12-02: the ever-finalized walk is capped and stops on a missing
     * block. "No finalized epoch in the part I could read" must NOT reopen the
     * bootstrap window: past the cap the absence is unproven and any active key
     * could otherwise propose.
     */
    @Test
    void anIncompleteAncestryWalkKeepsTheBootstrapWindowClosed() throws Exception {
        NetworkParameters params = TestParams.get();
        long spe = params.getSlotsPerEpoch();
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null, null);

        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block b1 = beacon(genesis, spe, spe, 1);
        Block b2 = beacon(b1, 2 * spe, 2 * spe, 2);
        // b2's parent (b1) is missing: the walk from b2 cannot reach genesis.
        Map<Sha256Hash, Block> ancestry = new HashMap<>();
        ancestry.put(genesis.getHash(), genesis);
        ancestry.put(b2.getHash(), b2);
        AncestryStore node = new AncestryStore(params, ancestry, new HashMap<>(), new byte[0], new byte[0],
                PQKey.createNew().getPubKey());

        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.server.data.TransientCheckException.class,
                () -> check.bootstrapWindow(node.proxy(), 2L, 3 * spe, b2),
                "an unreadable ancestry walk must defer, not open or close membership on this node");
    }

    /**
     * 2026-12-02: {@code storedAncestryAnchor} falls back to the beacon itself
     * when its reward parent is not local, so a non-null beacon always has an
     * anchor. If that beacon is not stored either, the ancestry walk cannot
     * start; "unreadable" must close the membership window, not open it. The
     * only {@code anchor == null} case is a null beacon object, which carries
     * no proposer to authenticate and is covered by the peer-hint test above.
     */
    @Test
    void aBeaconWithNoStoredAncestryClosesTheWindow() throws Exception {
        NetworkParameters params = TestParams.get();
        long spe = params.getSlotsPerEpoch();
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null, null);

        Block genesis = UtilGeneseBlock.createGenesis(params);
        // The beacon's reward parent is missing, so the anchor falls back to the
        // beacon itself — which is not stored either. Mature enough to have a
        // boundary epoch: the walk cannot start.
        Block missingParent = beacon(genesis, 99 * spe, 99, 99);
        Block child = beacon(missingParent, 100 * spe, 100, 100);
        Map<Sha256Hash, Block> ancestry = new HashMap<>();
        ancestry.put(genesis.getHash(), genesis); // neither parent nor child is stored
        AncestryStore node = new AncestryStore(params, ancestry, new HashMap<>(), new byte[0], new byte[0],
                PQKey.createNew().getPubKey());

        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.server.data.TransientCheckException.class,
                () -> check.bootstrapWindow(node.proxy(), 3L, 100 * spe, child),
                "a beacon whose ancestry cannot be read must defer membership authentication");
    }

    @Test
    void anUnreadableEverFinalizedScanIsReportedAsIncomplete() throws Exception {
        NetworkParameters params = TestParams.get();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getRewardChainLength(org.mockito.ArgumentMatchers.any())).thenReturn(1000L);
        when(store.get(org.mockito.ArgumentMatchers.any())).thenReturn(null);
        Block tip = UtilGeneseBlock.createGenesis(params);

        CasperService.AncestryFinality result = CasperService.finalityOnAncestry(tip, store,
                params.getSlotsPerEpoch(), 5L);

        assertEquals(-1L, result.highestFinalizedEpoch);
        assertFalse(result.complete, "a read failure must not report 'never finalized'");
    }

    private Block beacon(Block parent, long slot, long chainlength, int discriminator) throws Exception {
        return beacon(parent, slot, chainlength, discriminator, java.util.Collections.emptyList());
    }

    private Block beacon(Block parent, long slot, long chainlength, int discriminator,
            List<AttestationData> attestations) throws Exception {
        Block b = Block.createBlock(TestParams.get(), parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new java.util.HashSet<>());
        Transaction tx = new Transaction(TestParams.get());
        tx.setData(ri.toByteArray());
        b.addTransaction(tx);
        SlotData sd = new SlotData(slot, slot / TestParams.get().getSlotsPerEpoch(), discriminator,
                parent.getHash());
        sd.setAttestations(new ArrayList<>(attestations));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        b.addTransaction(SlotDataCodec.toTransaction(TestParams.get(), sd));
        return b;
    }

    private static AttestationData vote(PQKey validator, long targetEpoch, Sha256Hash source,
            Sha256Hash target) {
        AttestationData a = new AttestationData();
        a.setSlot(AttestationData.assignedSlot(validator.getPubKey(), targetEpoch,
                TestParams.get().getSlotsPerEpoch()));
        a.setEpoch(targetEpoch);
        a.setSourceEpoch(targetEpoch - 1);
        a.setTargetEpoch(targetEpoch);
        a.setSourceCheckpoint(source);
        a.setTargetCheckpoint(target);
        a.setValidatorPubkey(validator.getPubKey());
        net.bigtai.server.service.CasperService.useAttestationPolicy(TestParams.get());
        AttestationSigner.sign(a, validator, TestParams.get());
        return a;
    }

    private static final class AncestryStore implements java.lang.reflect.InvocationHandler {
        final NetworkParameters params;
        final Map<Sha256Hash, Block> blocks;
        final Map<String, byte[]> pos;
        final byte[] fsep;
        final byte[] sharedSnapshot;
        final byte[] voter;

        AncestryStore(NetworkParameters params, Map<Sha256Hash, Block> blocks, Map<String, byte[]> commonPos,
                byte[] fsep, byte[] sharedSnapshot, byte[] voter) {
            this.params = params;
            this.blocks = blocks;
            this.pos = new HashMap<>(commonPos);
            this.fsep = fsep;
            this.sharedSnapshot = sharedSnapshot;
            this.voter = voter;
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] arguments) throws Throwable {
            switch (method.getName()) {
                case "getPosState": {
                    String service = (String) arguments[0];
                    String key = (String) arguments[1];
                    if ("randao".equals(service)
                            && net.bigtai.server.service.RandaoService.FINALIZED_SELECTION_EPOCH_KEY.equals(key)) {
                        return fsep;
                    }
                    if ("posvalidators".equals(service) && key.equals("validators_3")) {
                        return sharedSnapshot;
                    }
                    return pos.get(service + "/" + key);
                }
                case "savePosState":
                    pos.put(arguments[0] + "/" + arguments[1], (byte[]) arguments[2]);
                    return null;
                case "deletePosState":
                    pos.remove(arguments[0] + "/" + arguments[1]);
                    return null;
                case "get":
                    return blocks.get(arguments[0]);
                case "getRewardChainLength": {
                    Block b = blocks.get(arguments[0]);
                    if (b == null || b.getBlockType() == BlockType.BLOCKTYPE_INITIAL
                            || b.getTransactions() == null || b.getTransactions().isEmpty()) {
                        return -1L;
                    }
                    try {
                        return chainlength(b);
                    } catch (Exception e) {
                        return -1L;
                    }
                }
                case "getRewardConfirmed":
                    return false;
                case "getActiveStakeDepositsOnAncestry": {
                    List<StakeRecord> active = new ArrayList<>();
                    active.add(new StakeRecord(voter, BigInteger.valueOf(1000), null));
                    return active;
                }
                case "toString":
                    return "AncestryStore";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == arguments[0];
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        }

        private static long chainlength(Block block) throws Exception {
            return new RewardInfo().parseChecked(block.getTransactions().get(0).getData()).getChainlength();
        }
    }
}
