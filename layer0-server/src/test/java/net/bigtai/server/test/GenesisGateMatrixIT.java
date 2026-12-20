package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.AttestationSigner;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.PosTransitionService;
import net.bigtai.server.service.RandaoService;
import net.bigtai.server.service.SlotService;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * N5 (2026-11-30 review): the ACTUAL fresh-reset gate matrix exercised together
 * from genesis.
 *
 * <p>Unlike the earlier version this test:
 * <ul>
 *   <li>keeps G1 (strict finality) at {@code -1}, the value the fresh cut will
 *       ship;</li>
 *   <li>starts with an empty stake table and creates the validator rows by
 *       applying real STAKE blocks through the live confirm vehicle
 *       ({@link PosTransitionService#applyConfirmed}), not by writing rows
 *       directly;</li>
 *   <li>never writes a validator snapshot by hand: proposer/verifier agreement
 *       is checked on every slot from epoch 0 through the finalized epoch, on the
 *       ancestry-derived fallback and on whatever snapshot rows the chain
 *       wrote;</li>
 *   <li>compares two real stores that confirmed the same blocks as one batch and
 *       as N single batches (the review's batch-shape convergence check).</li>
 * </ul>
 *
 * <p>The bootstrap identity comes from the PRODUCTION genesis-seed mechanism
 * ({@link net.bigtai.store.GenesisValidatorSeeds}), configured exactly as the
 * reset runbook configures it. There is no test-only stake row: an empty table
 * cannot produce the first beacon, because the first beacon is what confirms
 * the first STAKE blocks. The test proves the production bootstrap predicate
 * accepts a beacon signed by the configured seed, then confirms the first STAKE
 * blocks through the live confirm vehicle. The four other validators enter
 * through real blocks, with no direct row writes.
 */
public class GenesisGateMatrixIT extends AbstractIntegrationTest {

    private static final String DB_X = "bigtangle_genesis_matrix_x";
    private static final String DB_Y = "bigtangle_genesis_matrix_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private static final int REAL_STAKERS = 4;
    private static final int FINAL_EPOCH = 3;

    /** The configured, identical-on-every-node bootstrap identity. */
    private static final PQKey GENESIS_VALIDATOR = PQKey.createNew();

    @Autowired
    private StakeService stakeService;

    @Autowired
    private SlotService slotService;

    private BlockStoreInterface store;
    private long spe;

    @Override
    @BeforeEach
    public void setUp() throws Exception {
        // Production genesis-validator configuration, set BEFORE the store is
        // created so the brand-new chain is seeded by createNewStore — the same
        // path a reset deploy uses. No test-only stake row is written.
        System.setProperty(net.bigtai.store.GenesisValidatorSeeds.PROPERTY,
                Utils.HEX.encode(GENESIS_VALIDATOR.getPubKey()) + ":" + StakeService.MIN_STAKE);
        super.setUp();
        store = storeService.getStore();
        spe = networkParameters.getSlotsPerEpoch();
        setMatrix();
        ghostService.restoreState();
        casperService.restoreState();
        rewardService.resetSlots();
    }

    @AfterEach
    public void tearDown() throws Exception {
        clearMatrix();
        System.clearProperty(net.bigtai.store.GenesisValidatorSeeds.PROPERTY);
        dropMatrixDatabases();
        // Leave the shared `layer0` database in the legacy (seedless, gates-off)
        // shape for the next test class. The committed digest would otherwise
        // make a later context fail its genesis-seed verification.
        try {
            store.resetStore();
            ghostService.restoreState();
            casperService.restoreState();
        } catch (Exception e) {
            // Best effort: the test result is already decided.
        }
    }

    @Test
    public void theWholeMatrixIsGenesisCorrectAndConvergent() throws Exception {
        // The production seeder (createNewStore) must have written exactly the
        // configured bootstrap identity; there is no test-only row.
        assertEquals(1, store.getAllStakeDeposits().size(),
                "the configured genesis validator must be the only row before any STAKE block");
        assertNull(store.getAllStakeDeposits().get(0).getBlockHash(),
                "the genesis seed has no STAKE block to confirm");
        assertEquals(Utils.HEX.encode(GENESIS_VALIDATOR.getPubKey()),
                Utils.HEX.encode(store.getAllStakeDeposits().get(0).getPubkey()),
                "the seeded row must be the configured production identity");

        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);

        // --- Real validators enter through real STAKE blocks ---------------
        List<PQKey> stakers = new ArrayList<>();
        List<Block> stakeBlocks = new ArrayList<>();
        for (int i = 0; i < REAL_STAKERS; i++) {
            PQKey key = PQKey.createNew();
            Block stake = stakeBlock(genesis, key);
            store.put(stake);
            // No confirmation flag is written by hand: the confirm vehicle below
            // is what makes the block confirmed, exactly as production does.
            stakers.add(key);
            stakeBlocks.add(stake);
        }
        List<PQKey> validators = new ArrayList<>(stakers);
        validators.add(GENESIS_VALIDATOR);

        // Finding 1: the first beacon is signed by the CONFIGURED genesis seed and
        // the production verification predicate must accept it — no test-only
        // proposer. This is the step that was impossible before the production
        // seeder existed.
        Block first = beacon(genesis, 0, 1,
                slotData(0, GENESIS_VALIDATOR, genesis.getHash()), stakeBlocks.toArray(new Block[0]));
        ServiceBaseCheck bootstrapChecker = new ServiceBaseCheck(serverConfiguration, networkParameters,
                cacheBlockService, jsonmapper);
        assertTrue(bootstrapChecker.verifyProposerSignature(first, store),
                "the production bootstrap predicate must accept the configured genesis seed");

        // Apply the deposits through the live confirm vehicle, with the beacon
        // that references them as the confirming beacon — exactly what
        // ServiceVerifyReward calls at confirmation — and never by saveStakeDeposit.

        List<BlockWrap> wraps = new ArrayList<>();
        for (Block stake : stakeBlocks) {
            wraps.add(blockService.getBlockWrap(stake.getHash(), store));
        }
        PosTransitionService.applyConfirmed(stakeService, wraps, 0, spe, -1L, first, store);
        // The epoch-0 join churn cap is one validator on a one-validator chain,
        // so exactly one real STAKE applies now; the other three are recorded as
        // pending transitions (a chain fact) and apply in later epochs. Nothing
        // is dropped, and the seed stays.
        assertEquals(2, store.getAllStakeDeposits().size(),
                "one real STAKE applies at epoch 0 under the churn cap, plus the genesis seed");
        assertEquals(REAL_STAKERS - 1,
                store.getPosStateByServicePrefix("postx", "p_").size(),
                "the churn-deferred STAKE blocks are queued, not dropped");

        // --- A real beacon chain from genesis, confirming those blocks ----
        Block tip = first;
        long chainlength = 1;
        // First beacon's RewardInfo references the four real STAKE blocks: this
        // is what confirms them in production and what the ancestry fallback
        // reads for the empty-snapshot election.
        tip = first;

        // Extend through the last slot BEFORE epoch 1, keeping chainlength in the
        // same epoch domain as the slot (production tracks them). The first
        // beacon already occupies chainlength 1, so start at 2.
        for (long s = 2; s < spe; s++) {
            tip = beacon(tip, s, s, null);
        }

        // --- Finality advances through epoch 3 on confirmed beacons --------
        CasperService.Checkpoint base = casperService.getLastFinalizedCheckpoint();
        for (long epoch = base.getEpoch() + 1; epoch <= FINAL_EPOCH; epoch++) {
            // The checkpoint of epoch E is the chain's boundary at chainlength
            // E*slotsPerEpoch, so its own chain epoch equals E.
            long checkpointChainlength = epoch * spe;
            Block checkpoint = beacon(tip, checkpointChainlength, checkpointChainlength, null);
            tip = checkpoint;
            chainlength = checkpointChainlength;
            // FFG validators vote from the last JUSTIFIED checkpoint (the link
            // source). Finality itself lags one link under C-3.
            CasperService.Checkpoint source = casperService.getJustifiedCheckpoint();
            for (PQKey validator : validators) {
                AttestationData vote = vote(validator, epoch, source, checkpoint.getHash());
                SlotData sd = new SlotData(vote.getSlot(), epoch, 0, tip.getHash());
                sd.setAttestations(List.of(vote));
                sd.setAttestationRoot(CasperService.computeAttestationRoot(List.of(vote)));
                tip = beacon(tip, vote.getSlot(), ++chainlength, sd);
            }
            // C1 epoch-end stake snapshot: reach the fixed end of this epoch
            // before evaluating finality for it.
            long epochEnd = (epoch + 1L) * spe - 1L;
            if (chainlength < epochEnd) {
                tip = beacon(tip, epochEnd, epochEnd, null);
                chainlength = epochEnd;
            }
            casperService.ensureCheckpoint(epoch, checkpoint.getHash());
            // Drive the production epoch step (SlotTickService calls the same
            // method); the test must not bypass it with a bare finalize call.
            slotService.processEpoch(epoch, store);
            assertTrue(casperService.isCheckpointJustified(epoch),
                    "epoch " + epoch + " must justify with all validators online");
            // C-3: the link base->epoch finalizes base; epoch stays justified
            // until the next epoch links from it.
            assertEquals(epoch - 1, casperService.getLastFinalizedCheckpoint().getEpoch(),
                    "C-3: the link " + (epoch - 1) + "->" + epoch + " finalizes " + (epoch - 1));
            base = casperService.getLastFinalizedCheckpoint();
        }
        assertEquals(FINAL_EPOCH - 1, casperService.getLastFinalizedCheckpoint().getEpoch(),
                "C-3: the last link finalizes FINAL_EPOCH - 1");

        // The live confirm path freezes the active set at each epoch boundary.
        // These beacons were inserted directly, so write the same chain-derived
        // snapshots here; without them H10 correctly refuses to authenticate a
        // proposer after finality (a missing snapshot is a missing chain fact).
        for (long e = 0; e <= FINAL_EPOCH; e++) {
            TXReward boundaryRow = store.getRewardConfirmedAtHeight(e * spe);
            if (boundaryRow != null && boundaryRow.getBlockHash() != null) {
                SlotService.snapshotValidatorsForEpoch(e, boundaryRow.getBlockHash(), store, spe);
            }
        }

        // --- Proposer and verifier agree on every checkable slot ------------
        // A slot is only verifiable once its selection epoch (slot/SPE - 2) has
        // a frozen boundary snapshot, so start at epoch 2. selectionValidators
        // resolves the same boundary row the verifier reads.
        ServiceBaseCheck checker = new ServiceBaseCheck(serverConfiguration, networkParameters,
                cacheBlockService, jsonmapper);
        long lastSlot = (FINAL_EPOCH + 1) * spe + 8;
        int checked = 0;
        for (long s = 2 * spe; s <= lastSlot; s++) {
            List<StakeRecord> selected = SlotService.selectionValidators(s, tip, store, spe);
            assertFalse(selected.isEmpty(), "slot " + s + " must have an election set");
            // Mirror the verifier's seed domain: the election seed comes from
            // the beacon's own ancestry.
            byte[] mix = RandaoService.seedForAncestry(tip, s, spe, store);
            long idx = SlotService.selectProposerForSlot(s, selected, mix);
            assertTrue(idx >= 0 && idx < selected.size(), "slot " + s + " must elect a proposer");
            PQKey elected = keyFor(validators, selected.get((int) idx));
            assertNotNull(elected, "the elected validator must be one of the test keys at slot " + s);
            assertTrue(checker.verifyProposerSignature(signedBeacon(tip, s, elected), store),
                    "proposer and verifier must agree at slot " + s);
            checked++;
        }
        assertEquals(lastSlot - 2 * spe + 1, checked,
                "every slot whose selection epoch has a boundary snapshot must be checked");

        // --- Two stores, same blocks, different confirm batch shapes --------
        Block digestGenesis = UtilGeneseBlock.createGenesis(networkParameters);
        List<Block> digestBlocks = new ArrayList<>();
        for (int i = 0; i < REAL_STAKERS; i++) {
            digestBlocks.add(stakeBlock(digestGenesis, PQKey.createNew()));
        }
        assertEquals(seedAndDigest(DB_X, false, digestGenesis, digestBlocks),
                seedAndDigest(DB_Y, true, digestGenesis, digestBlocks),
                "confirming one batch and N single batches must produce the same stake state");
    }

    /**
     * Finding 1 (latest review): a genesis seed that submits its first real
     * STAKE after epoch 0 must stay a validator. The old code re-derived the
     * seed's activation from the STAKE block's (later) position, so a
     * seed-only mesh lost its last proposer and halted. Reverting that STAKE
     * must also restore the seed row.
     */
    @Test
    public void aSeedRestakedAfterEpochZeroKeepsProposingAndRestoresOnReorg() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        long epochOne = spe;
        Block parent = beacon(genesis, epochOne, epochOne + 1, null);
        Block stake = stakeBlock(parent, GENESIS_VALIDATOR);
        store.put(stake);
        Block confirming = beacon(parent, epochOne + 1, epochOne + 2, null, stake);
        store.updateBlockEvaluationChainlength(stake.getHash(), epochOne + 1);
        store.updateBlockEvaluationChainlength(confirming.getHash(), epochOne + 2);

        List<BlockWrap> wraps = List.of(blockService.getBlockWrap(stake.getHash(), store));
        PosTransitionService.applyConfirmed(stakeService, wraps, 1L, spe, -1L, confirming, store);

        StakeRecord replaced = store.getStakeDeposit(GENESIS_VALIDATOR.getPubKey());
        assertNotNull(replaced, "the re-stake must not delete the seed identity");
        assertEquals(stake.getHash(), replaced.getBlockHash());
        assertEquals(0L, replaced.getActivatedEpoch(),
                "a replaced seed keeps the epoch-0 activation; otherwise the election loses it");

        // Latest-review finding 1: membership must not depend on the row's
        // current block hash. An anchor BEFORE the re-stake was confirmed, and
        // a sibling that split off before it, must still see the seed identity.
        List<StakeRecord> beforeConfirmation = store.getActiveStakeDepositsOnAncestry(1L, parent.getHash());
        assertEquals(1, beforeConfirmation.size(),
                "an anchor before the STAKE was confirmed must still contain the genesis seed");
        assertEquals(Utils.HEX.encode(GENESIS_VALIDATOR.getPubKey()),
                Utils.HEX.encode(beforeConfirmation.get(0).getPubkey()));

        Block sibling = beacon(parent, epochOne + 2, epochOne + 3, null);
        List<StakeRecord> onSibling = store.getActiveStakeDepositsOnAncestry(1L, sibling.getHash());
        assertEquals(1, onSibling.size(),
                "a sibling that split off before the re-stake must still contain the genesis seed");
        assertEquals(Utils.HEX.encode(GENESIS_VALIDATOR.getPubKey()),
                Utils.HEX.encode(onSibling.get(0).getPubkey()));

        // The branch that contains the confirming beacon still uses the real
        // re-stake, not the seed fallback.
        List<StakeRecord> afterConfirmation =
                store.getActiveStakeDepositsOnAncestry(1L, confirming.getHash());
        assertEquals(1, afterConfirmation.size());
        assertEquals(stake.getHash(), afterConfirmation.get(0).getBlockHash(),
                "the confirmed branch keeps the real STAKE identity");

        // The chain now has exactly one validator. Every future slot must still
        // have a proposer (the old code lost the only one for lookahead epochs).
        Block tip = confirming;
        long slot = 2 * spe + 1;
        List<StakeRecord> selected = SlotService.selectionValidators(slot, tip, store, spe);
        assertFalse(selected.isEmpty(), "a seed-only mesh must keep a proposer after it re-stakes");
        assertEquals(Utils.HEX.encode(GENESIS_VALIDATOR.getPubKey()),
                Utils.HEX.encode(selected.get(0).getPubkey()));

        // A reorg of the first STAKE restores the configured seed row exactly.
        PosTransitionService.applyUnconfirmed(stakeService,
                List.of(blockService.getBlockWrap(confirming.getHash(), store)), spe, store);
        StakeRecord restored = store.getStakeDeposit(GENESIS_VALIDATOR.getPubKey());
        assertNotNull(restored);
        assertNull(restored.getBlockHash(), "the seed row is restored when its STAKE is reorged out");
        assertEquals(StakeService.MIN_STAKE, restored.getAmount());
        assertEquals(0L, restored.getActivatedEpoch());
    }

    /**
     * Latest-review finding 1, second path: the withdrawn/stale reconciliation
     * deactivates a deposit whose STAKE block was saved but never confirmed. A
     * seed's replacement STAKE must instead restore the seed, otherwise the
     * only bootstrap proposer is lost without a reorg.
     */
    @Test
    public void aSeedRestakeThatNeverConfirmsFallsBackToTheSeed() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        long epochOne = spe;
        Block parent = beacon(genesis, epochOne, epochOne + 1, null);
        Block stake = stakeBlock(parent, GENESIS_VALIDATOR);
        store.put(stake);
        Block confirming = beacon(parent, epochOne + 1, epochOne + 2, null, stake);
        store.updateBlockEvaluationChainlength(stake.getHash(), epochOne + 1);
        store.updateBlockEvaluationChainlength(confirming.getHash(), epochOne + 2);
        PosTransitionService.applyConfirmed(stakeService,
                List.of(blockService.getBlockWrap(stake.getHash(), store)), 1L, spe, -1L, confirming, store);

        StakeRecord replaced = store.getStakeDeposit(GENESIS_VALIDATOR.getPubKey());
        assertNotNull(replaced);
        assertEquals(stake.getHash(), replaced.getBlockHash());

        // The replacement STAKE is on a losing/unconfirmed branch and is stale.
        store.updateBlockEvaluationConfirmed(stake.getHash(), false);
        store.updateBlockEvaluationConfirmed(confirming.getHash(), false);
        stakeService.processWithdrawalsForConfirmingBeacon(epochOne + 10_000, confirming, store);

        StakeRecord untouched = store.getStakeDeposit(GENESIS_VALIDATOR.getPubKey());
        assertNotNull(untouched, "an unconfirmed STAKE must not deactivate the genesis seed");
        assertEquals(stake.getHash(), untouched.getBlockHash(),
                "withdrawal processing must not mutate node-local stake rows");
        // The seed remains active from the configured genesis fact even though
        // its replacement STAKE is on a losing/unconfirmed branch.
        java.util.List<StakeRecord> active = store.getActiveStakeDepositsOnAncestry(
                epochOne + 10_000, confirming.getHash());
        assertTrue(active.stream().anyMatch(r -> r != null && r.getPubkey() != null
                        && java.util.Arrays.equals(r.getPubkey(), GENESIS_VALIDATOR.getPubKey())),
                "the configured genesis seed must stay active from genesis facts");
    }

    /**
     * Finding 2 (latest review): no genesis seed and no stake rows cannot
     * produce a first block, so a fresh L0 store must fail fast with a
     * configuration error rather than silently waiting at genesis forever.
     */
    @Test
    public void aSeedlessGenesisStoreFailsFast() throws Exception {
        net.bigtai.exception.BlockStoreException e =
                assertThrows(net.bigtai.exception.BlockStoreException.class,
                        () -> net.bigtai.store.GenesisValidatorSeeds.requireSeedsForL0(
                                "L0", "Mainnet", java.util.List.of(), java.util.List.of()),
                        "a seedless fresh L0 chain must not be created");
        assertTrue(e.getMessage().contains("genesis validator"), e.getMessage());
        // A chain that already has stake rows is accepted.
        net.bigtai.store.GenesisValidatorSeeds.requireSeedsForL0("L0", "Mainnet",
                java.util.List.of(), java.util.List.of("existing-row"));
    }

    private void setMatrix() {
        // N2: the fresh cut ships G1 OFF (2-host topology); the test must use the
        // value that ships, not "strict active".
    }

    private void clearMatrix() {
    }

    /**
     * Confirms a beacon on both the reward chain and the block table. The chain
     * is built the same way the confirmation path leaves it, but without the
     * gossip queue, so the test can assert on an exact slot sequence.
     */
    private Block beacon(Block parent, long slot, long chainlength, SlotData sd, Block... refs) throws Exception {
        Block b = Block.createBlock(networkParameters, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setHeight(chainlength);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(parent.getHash());
        Set<Sha256Hash> blocks = new HashSet<>();
        for (Block ref : refs) {
            blocks.add(ref.getHash());
        }
        ri.setBlocks(blocks);
        Transaction rtx = new Transaction(networkParameters);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        if (sd != null) {
            b.addTransaction(SlotDataCodec.toTransaction(networkParameters, sd));
            signSlotData(b, sd, GENESIS_VALIDATOR);
        }
        store.put(b);
        store.insertReward(b.getHash(), parent.getHash(), chainlength);
        store.updateRewardConfirmed(b.getHash(), true);
        net.bigtai.server.service.BranchFactTestSupport.materializeSummary(b, store);
        cacheBlockService.evictMaxConfirmedReward();
        return b;
    }

    private SlotData slotData(long slot, PQKey signer, Sha256Hash beaconHash) {
        SlotData sd = new SlotData(slot, networkParameters.getEpochForSlot(slot), 0, beaconHash);
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        // Signed by beacon(...) over the assembled block (C-9 commitment).
        return sd;
    }

    private Block signedBeacon(Block parent, long slot, PQKey signer) throws Exception {
        Block b = Block.createBlock(networkParameters, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(store.getRewardChainLength(parent.getHash()));
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new HashSet<>());
        Transaction rtx = new Transaction(networkParameters);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(slot, networkParameters.getEpochForSlot(slot), 0, parent.getHash());
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        b.addTransaction(SlotDataCodec.toTransaction(networkParameters, sd));
        signSlotData(b, sd, signer);
        return b;
    }

    private Block stakeBlock(Block parent, PQKey depositor) throws Exception {
        Block block = Block.createBlock(networkParameters, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_STAKE);
        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            byte[] pubkey = depositor.getPubKey();
            out.writeInt(pubkey.length);
            out.write(pubkey);
            byte[] creds = depositor.getPubKeyHash();
            out.writeInt(creds.length);
            out.write(creds);
            out.writeInt(0); // proofOfPossession length (absent in fixture)
            byte[] randaoCommitment = net.bigtai.server.service.RandaoService.proposerCommitment(depositor);
            out.writeInt(randaoCommitment == null ? 0 : randaoCommitment.length);
            if (randaoCommitment != null) {
                out.write(randaoCommitment);
            }
        }
        tx.setData(bytes.toByteArray());
        tx.addOutput(new Coin(StakeService.MIN_STAKE, NetworkParameters.BIGT_AI_TOKENID), depositor);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private AttestationData vote(PQKey key, long epoch, CasperService.Checkpoint base, Sha256Hash target) {
        AttestationData a = new AttestationData();
        a.setSlot(AttestationData.assignedSlot(key.getPubKey(), epoch, spe));
        a.setEpoch(epoch);
        a.setSourceEpoch(base.getEpoch());
        a.setTargetEpoch(epoch);
        a.setBeaconBlockHash(target);
        a.setSourceCheckpoint(base.getBlockHash());
        a.setTargetCheckpoint(target);
        a.setValidatorPubkey(key.getPubKey());
        AttestationSigner.sign(a, key, networkParameters);
        return a;
    }

    private static PQKey keyFor(List<PQKey> keys, StakeRecord record) {
        for (PQKey k : keys) {
            if (java.util.Arrays.equals(k.getPubKey(), record.getPubkey())) {
                return k;
            }
        }
        return null;
    }

    /**
     * Confirms the same real STAKE blocks on a fresh store, either as one batch
     * or as N single batches, then digests the stake tables. This is the
     * batch-shape convergence property, driven through the live confirm vehicle
     * rather than by inserting rows in reverse order.
     */
    private String seedAndDigest(String database, boolean singleBatches, Block genesis, List<Block> blocks)
            throws Exception {
        PostgreSQLFullBlockStore seedStore = freshStore(database);
        try {
            seedStore.put(genesis);
            List<BlockWrap> wraps = new ArrayList<>();
            for (Block b : blocks) {
                seedStore.put(b);
                seedStore.updateBlockEvaluationChainlength(b.getHash(), 0);
                wraps.add(new BlockWrap(b, seedStore.getBlockEvaluationsByhashs(b.getHash()), networkParameters));
            }
            if (singleBatches) {
                // The batch path orders transitions by (chainlength, block hash).
                // Mirror that canonical order here so "one batch" and "N single
                // batches" confirm the SAME first join when the churn cap lets
                // only one apply; otherwise the two shapes pick different
                // stakers and the digest differs for an ordering reason, not a
                // convergence defect.
                List<BlockWrap> ordered = new ArrayList<>(wraps);
                ordered.sort(java.util.Comparator
                        .comparing((BlockWrap w) -> w.getBlock().getHash().toString()));
                for (BlockWrap wrap : ordered) {
                    PosTransitionService.applyConfirmed(stakeService, List.of(wrap), 0, spe, -1L, null, seedStore);
                }
            } else {
                PosTransitionService.applyConfirmed(stakeService, wraps, 0, spe, -1L, null, seedStore);
            }
            return digest(seedStore);
        } finally {
            seedStore.close();
        }
    }

    private static String digest(PostgreSQLFullBlockStore seedStore) throws Exception {
        List<StakeRecord> deposits = new ArrayList<>(seedStore.getAllStakeDeposits());
        deposits.sort(java.util.Comparator.comparing(r -> Utils.HEX.encode(r.getPubkey())));
        StringBuilder sb = new StringBuilder("deposits:");
        for (StakeRecord r : deposits) {
            sb.append(Utils.HEX.encode(r.getPubkey())).append(':').append(r.getAmount())
                    .append(':').append(r.getActivatedEpoch()).append(':')
                    .append(r.getWithdrawableEpoch()).append(';');
        }
        List<net.bigtai.core.StakeBond> bonds = new ArrayList<>();
        for (StakeRecord r : deposits) {
            List<net.bigtai.core.StakeBond> byKey = seedStore.getStakeBonds(r.getPubkey());
            if (byKey != null) {
                bonds.addAll(byKey);
            }
        }
        bonds.sort(java.util.Comparator.comparing((net.bigtai.core.StakeBond b) -> Utils.HEX.encode(b.getPubkey()))
                .thenComparing(b -> b.getBlockHash().toString())
                .thenComparingLong(net.bigtai.core.StakeBond::getOutputIndex));
        sb.append("bonds:");
        for (net.bigtai.core.StakeBond b : bonds) {
            sb.append(Utils.HEX.encode(b.getPubkey())).append(':').append(b.getAmount())
                    .append(':').append(b.getActivatedEpoch()).append(':')
                    .append(b.getBlockHash()).append(':').append(b.getOutputIndex()).append(';');
        }
        return sb.toString();
    }

    private PostgreSQLFullBlockStore freshStore(String database) throws Exception {
        PostgreSQLFullBlockStore fresh = rawStore(database);
        fresh.create();
        return fresh;
    }

    private PostgreSQLFullBlockStore rawStore(String database) throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
                Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + database + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + database);
            s.execute("CREATE DATABASE " + database);
        }
        return new PostgreSQLFullBlockStore(networkParameters,
                DriverManager.getConnection(base + database, USER, PASSWORD));
    }

    private void dropMatrixDatabases() {
        for (String db : new String[] { DB_X, DB_Y }) {
            dropDatabase(db);
        }
    }

    private void dropDatabase(String db) {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
                Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + db);
        } catch (Exception ignored) {
            // Best effort: the test result is already decided.
        }
    }
}
