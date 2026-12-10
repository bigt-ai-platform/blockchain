package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.Address;
import net.bigtai.core.BeaconCommitment;
import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.script.Script;
import net.bigtai.wallet.FreeStandingTransactionOutput;
import net.bigtai.wallet.Wallet;

/**
 * Regression for review finding P3
 * ({@code plan/l0-mempool-payment-consensus-review.md}): the beacon-connect
 * conflict gate in {@code ServiceVerifyReward.verifyRewardChainConfirmReferenced}
 * removes the WRONG blocks.
 *
 * <pre>
 * if (hasSpentInputs(allApprovedNewBlocks, true, store)) {
 *     allApprovedNewBlocks.removeIf(bw -> bw.getBlockEvaluation().getChainlength() &gt; 0);
 *     if (allApprovedNewBlocks.size() &lt;= 1) return;
 * }
 * </pre>
 *
 * <p>{@code hasSpentInputs} returns {@code true} when ANY input of ANY block in
 * the set is already spent, and it cannot distinguish "this reference was
 * already confirmed by an earlier beacon" (harmless, may be dropped) from "this
 * reference double-spends a confirmed output" (must never be confirmed). The
 * predicate drops every block with a positive chainlength — the beacon itself
 * and any already-confirmed reference — and leaves the conflicting loser in the
 * set. When at least one other pending reference keeps the set larger than one,
 * the call does not return early and {@code confirmBlocksSorted} confirms the
 * loser: its transaction spend overwrites {@code outputs.spenderblockhash}
 * (the batch UPDATE has no "only if still unspent" guard), so the confirmed
 * winner's spend is silently reassigned to the double spend.
 *
 * <p>Scenario: a proposer publishes a beacon naming a double-spend loser of an
 * output the chain already confirmed, plus one innocent pending block so the
 * trimmed set stays bigger than one. Every node must keep the output assigned
 * to the confirmed winner; today the loser is confirmed and the assignment is
 * stolen.
 */
public class ConfirmedReferenceConflictIT extends AbstractIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(ConfirmedReferenceConflictIT.class);

    private static final int CHAIN_LENGTH = 3;

    @org.springframework.beans.factory.annotation.Autowired
    private StakeService stakeService;

    @Override
    @BeforeEach
    public void setUp() throws Exception {
        super.setUp();
        ghostService.restoreState();
        casperService.restoreState();
        // Mirror a live validator set so beacon proposal/authentication and the
        // fork-choice stake totals are meaningful rather than the bootstrap
        // single-depositor fallback.
        for (int i = 0; i < 3; i++) {
            PQKey k = PQKey.createNew();
            store.saveStakeDeposit(new StakeRecord(k.getPubKey(), StakeService.MIN_STAKE, k.getPubKeyHash()));
            stakeService.activateValidator(k.getPubKey(), 0, store);
        }
    }

    /** Confirms a beacon chain of {@code n} beacons from genesis. */
    private void buildConfirmedChain(int n) throws Exception {
        Sha256Hash prev = UtilGeneseBlock.createGenesis(networkParameters).getHash();
        for (int i = 0; i < n; i++) {
            Block b = makeRewardBlock(prev, prev, prev);
            assertNotNull(b, "beacon " + i + " must be created");
            prev = b.getHash();
        }
        blockGraph.updateChain(false);
        assertEquals(n, cacheBlockService.getMaxConfirmedReward(store).getChainLength(),
                "precondition: chain confirmed");
    }

    private byte[] genesisKeySeed() {
        byte[] mlDsaSeed = new byte[32];
        java.util.Arrays.fill(mlDsaSeed, (byte) 0x01);
        return mlDsaSeed;
    }

    /** The genesis coinbase UTXO (index 0) — a real, confirmed, unspent row. */
    private UTXO genesisUtxo() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Transaction coinbaseTx = genesis.getTransactions().get(0);
        TransactionOutput genesisOut = coinbaseTx.getOutput(0);
        UTXO utxo = new UTXO();
        utxo.setHash(coinbaseTx.getHash());
        utxo.setIndex(0);
        utxo.setValue(genesisOut.getValue());
        utxo.setCoinbase(true);
        utxo.setScript(genesisOut.getScriptPubKey());
        PQKey genesisKey = PQKey.fromMLDSA(genesisKeySeed());
        utxo.setAddress(Address.fromHash160(networkParameters, genesisKey.getPubKeyHash()).toBase58());
        utxo.setBlockHash(genesis.getHash());
        utxo.setTokenid(networkParameters.BIGT_AI_TOKENID_STRING);
        utxo.setConfirmed(true);
        utxo.setSpent(false);
        return utxo;
    }

    /** Recipient key of the last {@link #buildSpendTx} output. */
    private PQKey lastRecipient;

    /** A signed spend of {@code source} paying everything to a fresh key. */
    private Transaction buildSpendTx(UTXO source, PQKey owner) throws Exception {
        FreeStandingTransactionOutput coin = new FreeStandingTransactionOutput(networkParameters, source);
        Wallet w = Wallet.fromKeys(networkParameters, owner);
        Transaction tx = new Transaction(networkParameters);
        tx.addInput(source.getBlockHash(), coin);
        PQKey recipient = PQKey.createNew();
        lastRecipient = recipient;
        // VX-1 (2026-12-17 review): full validation now runs at confirm, so the
        // spend must pay the normal fee or the beacon that names it is Invalid.
        Coin payout = source.getValue().subtract(Coin.FEE_DEFAULT);
        tx.addOutput(payout, Address.fromHash160(networkParameters, recipient.getPubKeyHash()));
        w.signTransaction(tx, null);
        return tx;
    }

    /** A batch block on the current DAG tip carrying exactly one transaction. */
    private Block saveBatchBlockWith(Transaction tx) throws Exception {
        Block base = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
        Block block = Block.createBlock(networkParameters, base, base);
        block.addTransaction(tx);
        try {
            blockSaveService.saveBatchBlock(block, store);
        } catch (Exception e) {
            // A double spend of an already-confirmed output may be rejected
            // outright at save time; it must still be stored (and parked) for
            // the beacon reference below, so keep the bytes.
            log.info("saveBatchBlock rejected {}: {}", block.getHashAsString(), e.getMessage());
            blockGraph.addNonChain(block, true, store, true, true, true);
        }
        assertNotNull(store.get(block.getHash()), "batch block must be stored");
        return block;
    }

    /**
     * A beacon that re-references an already-confirmed block and also names a
     * conflicting loser of the same output must never confirm the loser.
     */
    @Test
    public void conflictingReferenceMustNotStealAConfirmedSpend() throws Exception {
        // The conflict cache is a static ThreadLocal shared across the Spring
        // context; a previous test's resolution must not leak in here.
        ServiceBaseConfirmation.clearConflictCache();
        buildConfirmedChain(CHAIN_LENGTH);

        UTXO genesisUtxo = genesisUtxo();
        PQKey genesisOwner = PQKey.fromMLDSA(genesisKeySeed());
        TransactionOutPoint op = TransactionOutPoint.fromTransactionOutPoint4(networkParameters, 0,
                genesisUtxo.getBlockHash(), genesisUtxo.getTxHash());

        // 1. The WRITER: a batch block spending `op`, confirmed by the next
        //    beacon (the sweep references it because `op` is still unspent).
        Transaction winningTx = buildSpendTx(genesisUtxo, genesisOwner);
        PQKey winnerChangeOwner = lastRecipient;
        Block winner = saveBatchBlockWith(winningTx);
        Block confirmBeacon = makeRewardBlock();
        assertNotNull(confirmBeacon, "the winner's beacon must be created");
        TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
        assertEquals(CHAIN_LENGTH + 1, tip.getChainLength(), "precondition: the beacon extended the chain");

        UTXO afterWinner = getUTXO(op, store);
        assertTrue(afterWinner.isSpent(), "precondition: `op` is spent by the confirmed winner");
        assertEquals(winner.getHash(), afterWinner.getSpenderBlockHash(),
                "precondition: the confirmed winner owns the spend");
        assertTrue(getBlockEvaluation(winner.getHash(), store).isConfirmed(),
                "precondition: the winner is confirmed (positive chainlength)");

        // 2. The LOSER: a second spend of the same `op`. It is a valid block on
        //    its own; only the shared outpoint makes it a double spend.
        Transaction losingTx = buildSpendTx(genesisUtxo, genesisOwner);
        Block loser = saveBatchBlockWith(losingTx);
        assertFalse(getBlockEvaluation(loser.getHash(), store).isConfirmed(),
                "precondition: the loser is not confirmed");

        // 3. An innocent pending reference, so the conflict gate's trimmed set
        //    stays larger than one and the early return is not taken.
        UTXO winnerChange = getUTXO(winningTx.getOutput(0).getOutPointFor(winner.getHash()), store);
        assertNotNull(winnerChange, "precondition: the winner's output is indexed");
        Transaction innocentTx = buildSpendTx(winnerChange, winnerChangeOwner);
        Block innocent = saveBatchBlockWith(innocentTx);
        assertFalse(getBlockEvaluation(innocent.getHash(), store).isConfirmed(),
                "precondition: the innocent block is not confirmed");

        // 4. The beacon under test: extends the confirmed head, and names the
        //    conflicting loser plus one innocent pending block. The loser alone
        //    makes the conflict gate fire; the innocent block keeps the trimmed
        //    set larger than one so the early return is not taken. (Naming the
        //    confirmed winner as well would make the trigger order-dependent:
        //    the gate caches ONE verdict per outpoint, resolved from whichever
        //    claimant it visits first, and the winner-claimant path answers
        //    "no conflict" — see the P3 notes on the outpoint-keyed cache.)
        BlockWrap trunkWrap = blockService.getBlockWrap(confirmBeacon.getHash(), store);
        Block beacon = rewardService.createMiningRewardBlock(tip.getBlockHash(), trunkWrap, trunkWrap, false, store);
        assertNotNull(beacon, "beacon under test must be created");
        RewardInfo ri = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
        Set<Sha256Hash> refs = new HashSet<>();
        refs.add(loser.getHash());
        refs.add(innocent.getHash());
        ri.setBlocks(refs);
        beacon.getTransactions().get(0).setData(ri.toByteArray());
        resignBeacon(beacon);

        // 5. Deliver it through the production gossip path (save + updateChain),
        //    which reaches connectRewardBlock → verifyRewardChainConfirmReferenced.
        //    Driving handleNewBestChain directly would take a different branch
        //    (reorg/unwind) whenever the beacon is not classified as a plain
        //    head extension, and the conflict gate would never be reached.
        //
        //    The gate resolves conflict points through the @Cacheable("utxos")
        //    view and a thread-local conflict cache keyed by outpoint only. Both
        //    must see the confirmed spend: the sweep run while building the
        //    beacons above cached `op` as unspent, and reusing that resolution
        //    across the head change would make the gate fire never (that reuse
        //    is reported as part of P3, and is why the bug is intermittent live).
        ServiceBaseConfirmation.clearConflictCache();
        cacheBlockService.evictAllTransactionOutputs();
        blockSaveService.saveBlock(beacon, store);
        blockGraph.updateChain(false);

        // The beacon must be REJECTED: a declared reference set that spends an
        // output already spent on the beacon's ancestry is a conflicting set
        // (SettlementReferences.validateDeclared), not something the gate trims.
        assertNotEquals(beacon.getHash(), cacheBlockService.getMaxConfirmedReward(store).getBlockHash(),
                "a beacon declaring a conflicting reference must not connect");
        assertEquals(confirmBeacon.getHash(), cacheBlockService.getMaxConfirmedReward(store).getBlockHash(),
                "the confirmed head must stay on the pre-beacon chain");

        BlockEvaluation loserEval = getBlockEvaluation(loser.getHash(), store);
        UTXO after = getUTXO(op, store);
        log.info("after beacon connect: op.spent={} op.spender={} (winner={}) loser.confirmed={} "
                        + "loser.chainlength={} loser.solid={}",
                after.isSpent(), after.getSpenderBlockHash(), winner.getHash(),
                loserEval.isConfirmed(), loserEval.getChainlength(), loserEval.getSolid());

        // The confirmed chain's spend must not be reassigned to a double spend.
        assertAll(
                () -> assertEquals(winner.getHash(), after.getSpenderBlockHash(),
                        "P3: the double spend must not steal the confirmed winner's spend"),
                () -> assertFalse(loserEval.isConfirmed(),
                        "P3: a reference that double-spends a confirmed output must never be confirmed"),
                () -> assertTrue(getBlockEvaluation(winner.getHash(), store).isConfirmed(),
                        "the confirmed winner must stay confirmed"));
    }

    /**
     * P1: a spend of a PARKED double-spend loser's output must not confirm.
     *
     * <p>Conflict detection only asked whether an outpoint was already spent,
     * never whether the block that CREATED it could still enter the chain. A
     * parked loser keeps its output rows, so a child spending that output was
     * referenced and confirmed: the shared source output ended up spent twice
     * (once by the confirmed winner, once through the loser's child).
     */
    @Test
    public void spendOfParkedLosersOutputIsNotConfirmed() throws Exception {
        ServiceBaseConfirmation.clearConflictCache();
        buildConfirmedChain(CHAIN_LENGTH);

        UTXO genesisUtxo = genesisUtxo();
        PQKey owner = PQKey.fromMLDSA(genesisKeySeed());
        TransactionOutPoint op = TransactionOutPoint.fromTransactionOutPoint4(networkParameters, 0,
                genesisUtxo.getBlockHash(), genesisUtxo.getTxHash());

        // 1. The winner's spend of `op` confirms.
        Transaction winningTx = buildSpendTx(genesisUtxo, owner);
        PQKey winnerChangeOwner = lastRecipient;
        Block winner = saveBatchBlockWith(winningTx);
        assertNotNull(makeRewardBlock(), "the winner's beacon must be created");
        assertTrue(getBlockEvaluation(winner.getHash(), store).isConfirmed(),
                "precondition: the winner is confirmed");

        // 2. A double-spend loser of `op` is parked by the conflict gate.
        Transaction losingTx = buildSpendTx(genesisUtxo, owner);
        PQKey loserOwner = lastRecipient;
        Block loser = saveBatchBlockWith(losingTx);
        UTXO winnerChange = getUTXO(winningTx.getOutput(0).getOutPointFor(winner.getHash()), store);
        assertNotNull(winnerChange, "precondition: the winner's output is indexed");
        Block innocent = saveBatchBlockWith(buildSpendTx(winnerChange, winnerChangeOwner));

        TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
        BlockWrap headWrap = blockService.getBlockWrap(tip.getBlockHash(), store);
        Block parkBeacon = rewardService.createMiningRewardBlock(tip.getBlockHash(), headWrap, headWrap, false,
                store);
        assertNotNull(parkBeacon, "park beacon must be created");
        RewardInfo parkRefs = new RewardInfo().parseChecked(parkBeacon.getTransactions().get(0).getData());
        parkRefs.setBlocks(refsOf(loser.getHash(), innocent.getHash()));
        parkBeacon.getTransactions().get(0).setData(parkRefs.toByteArray());
        resignBeacon(parkBeacon);
        ServiceBaseConfirmation.clearConflictCache();
        cacheBlockService.evictAllTransactionOutputs();
        blockSaveService.saveBlock(parkBeacon, store);
        blockGraph.updateChain(false);
        assertNotEquals(parkBeacon.getHash(), cacheBlockService.getMaxConfirmedReward(store).getBlockHash(),
                "a beacon declaring a conflicting reference must not connect");
        BlockEvaluation loserEval = getBlockEvaluation(loser.getHash(), store);
        assertFalse(loserEval.isConfirmed(), "precondition: the loser is not confirmed");
        // Park the conflicted loser the way the sweep does, so the P1 child-spend
        // rule below is exercised on the same state.
        store.updateBlockEvaluationSolid(loser.getHash(), -1);
        loserEval = getBlockEvaluation(loser.getHash(), store);
        assertTrue(loserEval.getSolid() < 0, "precondition: the conflicted loser is parked");

        // 3. Spend the parked loser's output. Its row exists because the loser was
        //    saved solid before conflict detection parked it.
        UTXO loserUtxo = getUTXO(losingTx.getOutput(0).getOutPointFor(loser.getHash()), store);
        assertNotNull(loserUtxo, "precondition: the parked loser's output row exists");
        Transaction childTx = buildSpendTx(loserUtxo, loserOwner);
        Block child = saveBatchBlockWith(childTx);

        // 4. A beacon names the child; the pre-confirm conflict gate must refuse it.
        TXReward tip2 = cacheBlockService.getMaxConfirmedReward(store);
        BlockWrap headWrap2 = blockService.getBlockWrap(tip2.getBlockHash(), store);
        Block childBeacon = rewardService.createMiningRewardBlock(tip2.getBlockHash(), headWrap2, headWrap2,
                false, store);
        assertNotNull(childBeacon, "child beacon must be created");
        RewardInfo childRefs = new RewardInfo().parseChecked(childBeacon.getTransactions().get(0).getData());
        childRefs.setBlocks(refsOf(child.getHash()));
        childBeacon.getTransactions().get(0).setData(childRefs.toByteArray());
        ServiceBaseConfirmation.clearConflictCache();
        cacheBlockService.evictAllTransactionOutputs();
        blockSaveService.saveBlock(childBeacon, store);
        blockGraph.updateChain(false);

        BlockEvaluation childEval = getBlockEvaluation(child.getHash(), store);
        log.info("after P1 beacon: child.confirmed={} child.chainlength={} child.solid={}",
                childEval.isConfirmed(), childEval.getChainlength(), childEval.getSolid());
        assertFalse(childEval.isConfirmed(),
                "P1: a spend of a parked double-spend loser's output must not be confirmed");
    }

    /**
     * N1 (2026-11-30 review): the P1–P5 height gate at {@code 0} must reject a
     * transfer with a garbage signature FROM GENESIS. The double-spend cases
     * above cover the conflict gate; this one covers the validation half of the
     * same gate (P5), which had no genesis fixture.
     */
    @Test
    public void garbageSignatureTransferIsNotConfirmedUnderTheHeightGate() throws Exception {
        ServiceBaseConfirmation.clearConflictCache();
        buildConfirmedChain(CHAIN_LENGTH);

        UTXO genesisUtxo = genesisUtxo();
        PQKey owner = PQKey.fromMLDSA(genesisKeySeed());
        TransactionOutPoint op = TransactionOutPoint.fromTransactionOutPoint4(networkParameters, 0,
                genesisUtxo.getBlockHash(), genesisUtxo.getTxHash());

        Transaction tx = buildSpendTx(genesisUtxo, owner);
        byte[] program = tx.getInput(0).getScriptSig().getProgram();
        assertTrue(program.length > 0, "precondition: the spend carries a signature script");
        program[program.length - 1] ^= 0x5a;
        tx.getInput(0).setScriptSig(new Script(program));
        Block garbage = saveBatchBlockWith(tx);

        TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
        BlockWrap headWrap = blockService.getBlockWrap(tip.getBlockHash(), store);
        Block beacon = rewardService.createMiningRewardBlock(tip.getBlockHash(), headWrap, headWrap, false, store);
        assertNotNull(beacon, "beacon under test must be created");
        RewardInfo ri = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
        ri.setBlocks(refsOf(garbage.getHash()));
        beacon.getTransactions().get(0).setData(ri.toByteArray());
        resignBeacon(beacon);

        ServiceBaseConfirmation.clearConflictCache();
        cacheBlockService.evictAllTransactionOutputs();
        blockSaveService.saveBlock(beacon, store);
        blockGraph.updateChain(false);

        BlockEvaluation garbageEval = getBlockEvaluation(garbage.getHash(), store);
        UTXO after = getUTXO(op, store);
        assertAll(
                () -> assertFalse(garbageEval.isConfirmed(),
                        "P5: a transfer with an invalid signature must never be confirmed"),
                () -> assertFalse(after.isSpent(),
                        "P5: the garbage-signature spend must not consume the confirmed output"),
                () -> assertTrue(getBlockEvaluation(genesisUtxo.getBlockHash(), store).isConfirmed(),
                        "the confirmed chain itself must stay intact"));
    }

    /**
     * N1/M4c (2026-11-30 review): an EMPTY signature is not a forgery that the
     * caller's solidity path will catch — the batch-save producer shortcut
     * remembers the block as validated. Under the height gate the confirm-time
     * re-check must reject an unsigned spend exactly like a garbage one.
     */
    @Test
    public void unsignedTransferIsNotConfirmedUnderTheHeightGate() throws Exception {
        ServiceBaseConfirmation.clearConflictCache();
        buildConfirmedChain(CHAIN_LENGTH);

        UTXO genesisUtxo = genesisUtxo();
        PQKey owner = PQKey.fromMLDSA(genesisKeySeed());
        TransactionOutPoint op = TransactionOutPoint.fromTransactionOutPoint4(networkParameters, 0,
                genesisUtxo.getBlockHash(), genesisUtxo.getTxHash());

        Transaction tx = buildSpendTx(genesisUtxo, owner);
        tx.getInput(0).setScriptSig(new Script(new byte[0]));
        Block unsigned = saveBatchBlockWith(tx);

        TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
        BlockWrap headWrap = blockService.getBlockWrap(tip.getBlockHash(), store);
        Block beacon = rewardService.createMiningRewardBlock(tip.getBlockHash(), headWrap, headWrap, false, store);
        assertNotNull(beacon, "beacon under test must be created");
        RewardInfo ri = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
        ri.setBlocks(refsOf(unsigned.getHash()));
        beacon.getTransactions().get(0).setData(ri.toByteArray());
        resignBeacon(beacon);

        ServiceBaseConfirmation.clearConflictCache();
        cacheBlockService.evictAllTransactionOutputs();
        blockSaveService.saveBlock(beacon, store);
        blockGraph.updateChain(false);

        BlockEvaluation unsignedEval = getBlockEvaluation(unsigned.getHash(), store);
        UTXO after = getUTXO(op, store);
        assertAll(
                () -> assertFalse(unsignedEval.isConfirmed(),
                        "an unsigned spend must never be confirmed under the height gate"),
                () -> assertFalse(after.isSpent(),
                        "an unsigned spend must not consume a confirmed output"),
                () -> assertTrue(getBlockEvaluation(genesisUtxo.getBlockHash(), store).isConfirmed(),
                        "the confirmed chain itself must stay intact"));
    }

    private static Set<Sha256Hash> refsOf(Sha256Hash... hashes) {
        Set<Sha256Hash> refs = new HashSet<>();
        java.util.Collections.addAll(refs, hashes);
        return refs;
    }

    /**
     * H-4 follow-up: the fixture replaces the beacon's referenced set after
     * {@code createMiningRewardBlock} signed it. The proposer signature covers
     * the whole-beacon commitment, so the test must re-sign after the edit.
     * (Before H-4 the sweep pre-parked the conflicting loser, and the generated
     * set already matched the replaced one, hiding this.)
     */
    private static void resignBeacon(Block beacon) throws Exception {
        SlotData sd = null;
        Transaction slotTx = null;
        for (Transaction tx : beacon.getTransactions()) {
            if (SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
                sd = SlotDataCodec.decode(tx);
                slotTx = tx;
                break;
            }
        }
        if (sd == null || slotTx == null) {
            return;
        }
        sd.setProposerSignature(RewardService.TEST_PROPOSER
                .sign(BeaconCommitment.compute(beacon, sd)).serialize());
        slotTx.setData(SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        beacon.invalidateTransactionHashes();
    }
}
