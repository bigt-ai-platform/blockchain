package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.GenesisValidatorSeeds;

/**
 * Latest-review finding 1: the pruned-anchor fallback must reconstruct
 * no-generation seed membership and weight from branch-indexed facts and apply
 * the same position, slash, exit and weight-only leak rules as the full-node
 * ancestry path.
 */
class PrunedAnchorSeedWeightTest {

    private TestParams params;
    private BranchTestStore backing;
    private PQKey seed;
    private BigInteger seedAmount;
    private Block genesis;
    private long slots;

    @BeforeEach
    void setUp() throws Exception {
        params = new TestParams();
        params.setSlotsPerEpoch(8L);
        slots = params.getSlotsPerEpoch();
        backing = new BranchTestStore(params);
        genesis = UtilGeneseBlock.createGenesis(params);
        backing.putBlock(genesis, 0L, true);
        seed = PQKey.createNew();
        seedAmount = StakeService.MIN_STAKE.multiply(BigInteger.valueOf(4));
        System.setProperty(GenesisValidatorSeeds.PROPERTY,
                Utils.HEX.encode(seed.getPubKey()) + ":" + seedAmount);
        StakeRecord row = new StakeRecord(seed.getPubKey(), seedAmount, seed.getPubKeyHash());
        row.setActivatedEpoch(0L);
        row.setTxHash(GenesisValidatorSeeds.seedMarker(seed.getPubKey()));
        backing.saveStakeDeposit(row);
    }

    @AfterEach
    void tearDown() {
        System.clearProperty(GenesisValidatorSeeds.PROPERTY);
    }

    @Test
    void prunedAnchorRetainsNoGenerationSeedWeight() throws Exception {
        Block anchor = anchor(genesis, genesis.getHash(), 4L * slots, List.of());
        prune(anchor);

        List<StakeRecord> active = prunedView().getActiveStakeDepositsOnAncestry(4L, anchor.getHash());

        StakeRecord found = seedRecord(active);
        assertNotNull(found, "a pruned anchor must not drop a no-generation seed");
        assertEquals(0, found.getAmount().compareTo(seedAmount));
    }

    @Test
    void prunedAnchorAppliesAnExitAtTheSamePositionBoundAsTheFullNode() throws Exception {
        Block exit = BranchFactTestSupport.exitBlock(params, genesis, seed.getPubKey(), 1);
        backing.putBlock(exit, 1L, true);
        Block anchor = anchor(genesis, genesis.getHash(), 4L * slots, List.of(exit.getHash()));
        BranchFactTestSupport.recordConfirmed(anchor, List.of(exit), backing.proxy());
        prune(anchor);

        List<StakeRecord> afterExit = prunedView().getActiveStakeDepositsOnAncestry(4L, anchor.getHash());
        assertTrue(afterExit.stream().noneMatch(this::isSeed),
                "an exited seed must be excluded at a later epoch");

        List<StakeRecord> beforeExit = prunedView().getActiveStakeDepositsOnAncestry(2L, anchor.getHash());
        StakeRecord found = seedRecord(beforeExit);
        assertNotNull(found, "the exit is above an earlier epoch's position bound");
        assertEquals(0, found.getAmount().compareTo(seedAmount));
    }

    @Test
    void prunedAnchorAppliesASlashFromTheBranchFact() throws Exception {
        Block slashing = slashingBlock(genesis, seed);
        backing.putBlock(slashing, 2L, true);
        Block anchor = anchor(genesis, genesis.getHash(), 4L * slots, List.of(slashing.getHash()));
        BranchFactTestSupport.recordConfirmed(anchor, List.of(slashing), backing.proxy());
        prune(anchor);

        List<StakeRecord> active = prunedView().getActiveStakeDepositsOnAncestry(4L, anchor.getHash());
        assertTrue(active.stream().noneMatch(this::isSeed),
                "a slashed seed must be excluded when the anchor is pruned");
    }

    @Test
    void prunedAnchorSubtractsAWeightOnlyLeakOnThisBranch() throws Exception {
        Block boundary = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(),
                20L, List.of());
        backing.putBlock(boundary, 20L, true);
        BranchFactTestSupport.recordConfirmed(boundary, List.of(), backing.proxy());
        Block anchor = anchor(boundary, boundary.getHash(), 4L * slots, List.of());
        prune(boundary);
        prune(anchor);
        backing.pos.put(BranchTestStore.key(CasperService.LEAK_SERVICE, "leakb_2"),
                boundary.getHash().getBytes());
        backing.pos.put(BranchTestStore.key(CasperService.LEAK_SERVICE,
                "delta_2_" + Utils.HEX.encode(seed.getPubKey())),
                ("v2:" + seedAmount + ":0:" + seedAmount)
                        .getBytes(StandardCharsets.UTF_8));

        List<StakeRecord> leaked = prunedView().getActiveStakeDepositsOnAncestry(4L, anchor.getHash());
        StakeRecord found = seedRecord(leaked);
        assertNotNull(found, "the leaked seed remains a member");
        assertEquals(0, found.getAmount().compareTo(BigInteger.ZERO),
                "a weight-only leak on the branch must reduce the seed weight");

        List<StakeRecord> beforeLeak = prunedView().getActiveStakeDepositsOnAncestry(1L, anchor.getHash());
        StakeRecord prior = seedRecord(beforeLeak);
        assertNotNull(prior);
        assertEquals(0, prior.getAmount().compareTo(seedAmount),
                "a leak after the read epoch must not reduce the weight");
    }

    @Test
    void aLeakBoundaryOnASiblingBranchDoesNotReduceTheSeed() throws Exception {
        Block boundary = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(),
                20L, List.of());
        backing.putBlock(boundary, 20L, true);
        BranchFactTestSupport.recordConfirmed(boundary, List.of(), backing.proxy());
        Block anchor = anchor(genesis, genesis.getHash(), 4L * slots, List.of());
        Block sibling = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(),
                20L, List.of());
        backing.putBlock(sibling, 20L, true);
        BranchFactTestSupport.recordConfirmed(sibling, List.of(), backing.proxy());
        prune(anchor);
        backing.pos.put(BranchTestStore.key(CasperService.LEAK_SERVICE, "leakb_2"),
                sibling.getHash().getBytes());
        backing.pos.put(BranchTestStore.key(CasperService.LEAK_SERVICE,
                "delta_2_" + Utils.HEX.encode(seed.getPubKey())),
                ("v2:" + seedAmount + ":0:" + seedAmount)
                        .getBytes(StandardCharsets.UTF_8));

        StakeRecord found = seedRecord(
                prunedView().getActiveStakeDepositsOnAncestry(4L, anchor.getHash()));
        assertNotNull(found);
        assertEquals(0, found.getAmount().compareTo(seedAmount),
                "a sibling branch's leak boundary must not reduce this branch's seed");
    }

    @Test
    void missingAnchorIsNotMaskedByTheSeedFallback() throws Exception {
        Block anchor = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(),
                4L * slots, List.of());
        backing.putBlock(anchor, 4L * slots, true);
        // NOT pruned: the delegate failure is missing state, not pruning.
        BlockStoreInterface failing = (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                new InvocationHandler() {
                    final BlockStoreInterface delegate = backing.proxy();

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        String name = method.getName();
                        if ("getActiveStakeDepositsOnAncestry".equals(name)
                                || "getActiveStakeDepositsOnAncestryAtPosition".equals(name)) {
                            throw new TransientCheckException("stake ancestry anchor is not available");
                        }
                        try {
                            return method.invoke(delegate, args);
                        } catch (java.lang.reflect.InvocationTargetException e) {
                            throw e.getCause();
                        }
                    }
                });
        BlockStoreInterface view = AncestryFold.branchDerivedActiveStore(failing, List.of(), slots);
        assertThrows(TransientCheckException.class,
                () -> view.getActiveStakeDepositsOnAncestry(4L, anchor.getHash()),
                "a non-pruned missing anchor must defer, not return a local seed fallback");
    }

    @Test
    void configuredSeedIgnoresMutableLocalRowAmount() throws Exception {
        Block anchor = anchor(genesis, genesis.getHash(), 4L * slots, List.of());
        prune(anchor);
        StakeRecord mutated = backing.deposits.get(Utils.HEX.encode(seed.getPubKey()));
        mutated.setAmount(BigInteger.ONE);
        mutated.setSlashed(true);

        StakeRecord found = seedRecord(
                prunedView().getActiveStakeDepositsOnAncestry(4L, anchor.getHash()));
        assertNotNull(found);
        assertEquals(0, found.getAmount().compareTo(seedAmount),
                "configured seed weight comes from the immutable genesis configuration");
    }

    private Block anchor(Block parent, Sha256Hash prevReward, long chainlength,
            List<Sha256Hash> refs) throws Exception {
        Block anchor = BranchFactTestSupport.beacon(params, parent, prevReward, chainlength, refs);
        backing.putBlock(anchor, chainlength, true);
        BranchFactTestSupport.recordConfirmed(anchor, List.of(), backing.proxy());
        return anchor;
    }

    private Block slashingBlock(Block parent, PQKey key) throws Exception {
        AttestationData a = new AttestationData();
        a.setValidatorPubkey(key.getPubKey());
        a.setSlot(1L);
        a.setEpoch(0L);
        a.setSourceEpoch(0L);
        a.setTargetEpoch(1L);
        a.setBeaconBlockHash(Sha256Hash.of("slash-head".getBytes()));
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        block.setHeight(2);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        tx.setData(net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(
                Map.of("attestation1", a, "attestation2", a)));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private void prune(Block block) {
        backing.blocks.remove(block.getHash());
        backing.pruned.add(block.getHash());
    }

    private BlockStoreInterface prunedView() {
        BlockStoreInterface pruned = (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                new InvocationHandler() {
                    final BlockStoreInterface delegate = backing.proxy();

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        String name = method.getName();
                        if ("getActiveStakeDepositsOnAncestry".equals(name)
                                || "getActiveStakeDepositsOnAncestryAtPosition".equals(name)) {
                            throw new TransientCheckException(
                                    "stake ancestry anchor is not available (pruned)");
                        }
                        try {
                            return method.invoke(delegate, args);
                        } catch (java.lang.reflect.InvocationTargetException e) {
                            throw e.getCause();
                        }
                    }
                });
        return AncestryFold.branchDerivedActiveStore(pruned, List.of(), slots);
    }

    private boolean isSeed(StakeRecord record) {
        return record != null && record.getPubkey() != null
                && Utils.HEX.encode(seed.getPubKey()).equals(Utils.HEX.encode(record.getPubkey()));
    }

    private StakeRecord seedRecord(List<StakeRecord> records) {
        return records.stream().filter(this::isSeed).findFirst().orElse(null);
    }
}
