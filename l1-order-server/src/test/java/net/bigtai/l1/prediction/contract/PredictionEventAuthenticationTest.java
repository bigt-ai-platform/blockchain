package net.bigtai.l1.prediction.contract;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.ContractEventCancelInfo;
import net.bigtai.core.ContractEventInfo;
import net.bigtai.core.ContractEventRecord;
import net.bigtai.core.ContractExecutionResult;
import net.bigtai.core.KeyValue;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.TokenKeyValues;
import net.bigtai.core.Transaction;
import net.bigtai.core.TXReward;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.layer1.params.OrderMatchL1Params;
import net.bigtai.l1.contract.data.Contractresult;
import net.bigtai.l1.contract.store.ContractBlockStore;
import net.bigtai.l1.prediction.contract.PredictionContractExecutor.Event;
import net.bigtai.l1.prediction.handler.PredictionContractEventCancelHandler;
import net.bigtai.l1.prediction.handler.PredictionContractEventHandler;
import net.bigtai.params.NetworkParameters;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.ServiceBase;
import net.bigtai.server.service.base.handler.ContractConnectSupport;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.server.stablecoin.StablecoinPolicySupport;
import net.bigtai.store.BlockStoreInterface;

/**
 * What the executor must prove before crediting a beneficiary or settling a
 * market: the beneficiary signed the transaction that carries the event (not
 * merely some transaction in the block, and not merely by naming a public key),
 * the payout script derives from that verified key, and policy-controlled
 * tokens are rejected before settlement.
 */
class PredictionEventAuthenticationTest {

    /** ORDER chain parameters with the hardening active from chainlength 0. */
    private final NetworkParameters params = hardeningParams();
    private final PredictionContractExecutor executor = new PredictionContractExecutor();
    private final PredictionConfig cfg = new PredictionConfig("contract", new BigInteger("1000"), "coll-token",
            "yes-token", "no-token", "q?", 1000, 100, 500, BigInteger.TEN,
            List.of("r1", "r2", "r3"), 2);

    private static NetworkParameters hardeningParams() {
        OrderMatchL1Params p = new OrderMatchL1Params("ordermatch");
        p.setHardeningChainlength(0L);
        return p;
    }

    private Transaction eventTransaction(PQKey signer, Sha256Hash prevTx, Script prevScript, boolean signProperly) {
        return eventTransaction(signer, prevTx, prevScript, signProperly, null);
    }

    private Transaction eventTransaction(PQKey signer, Sha256Hash prevTx, Script prevScript, boolean signProperly,
            ContractEventInfo info) {
        Transaction tx = new Transaction(params);
        tx.addInput(Sha256Hash.ZERO_HASH, prevTx, 0, new Script(new byte[] {}));
        if (info != null) {
            tx.setData(info.toByteArray());
            tx.setDataClassName("ContractEventInfo");
        }
        // Sign the exact transaction that carries the event payload.
        Sha256Hash sighash = tx.hashForSignature(0, prevScript.getProgram(), Transaction.SigHash.ALL, false);
        Script scriptSig = signProperly
                ? ScriptBuilder.createInputScriptForPQ(signer.sign(sighash), signer)
                : new ScriptBuilder().data(new byte[] { 1, 2, 3, 4 }).data(signer.getPubKey()).build();
        tx.getInputs().get(0).setScriptSig(scriptSig);
        return tx;
    }

    private Block block(Transaction... txs) {
        return block(BlockType.BLOCKTYPE_CONTRACT_EVENT, txs);
    }

    private Block block(BlockType type, Transaction... txs) {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, type.name(), 0, 0);
        for (Transaction tx : txs) {
            block.addTransaction(tx);
        }
        return block;
    }

    /** The wallet's committed format: target + signer key + authorization in data. */
    private Transaction cancelTransaction(PQKey signer, Sha256Hash target) {
        var authorization = signer.sign(ContractEventCancelInfo.authorizationHash(target));
        Transaction tx = new Transaction(params);
        tx.setData(new ContractEventCancelInfo(target, signer.getPubKey(), authorization.serialize())
                .toByteArray());
        tx.setDataClassName("ContractEventCancelInfo");
        // dataSignature is excluded from the tx hash; the committed payload is
        // what the consensus handler verifies.
        tx.setDataSignature(authorization.serialize());
        return tx;
    }

    /** The pre-fix format: no committed authorization, only dataSignature. */
    private Transaction legacyCancelTransaction(PQKey signer, Sha256Hash target) {
        Transaction tx = new Transaction(params);
        tx.setData(new ContractEventCancelInfo(target).toByteArray());
        tx.setDataClassName("ContractEventCancelInfo");
        tx.setDataSignature(signer.sign(tx.getHash()).serialize());
        return tx;
    }

    private UTXO prevOut(String address, Script script, Sha256Hash txHash) {
        return new UTXO(txHash, 0, new Coin(BigInteger.TEN, Utils.HEX.decode("aa")), false, script, address,
                Sha256Hash.ZERO_HASH, "", null, "aa", false, true, false, 1, 0, 0, null);
    }

    private UTXO prevOut(String address, Script script, Sha256Hash txHash, BigInteger value, String tokenid) {
        return new UTXO(txHash, 0, new Coin(value, Utils.HEX.decode(tokenid)), false, script, address,
                Sha256Hash.ZERO_HASH, "", null, tokenid, false, true, false, 1, 0, 0, null);
    }

    /**
     * The wallet adds FEE_DEFAULT to a BIG-denominated burn but records only the
     * declared offer in ContractEventInfo. The fee is fee revenue, so it must be
     * neither credited as split collateral (which would pay out an unbacked
     * set) nor refunded by a failed action.
     */
    @Test
    void anAttachedBigFeeIsNotCreditedAsSplitCollateral() throws Exception {
        PQKey owner = PQKey.createNew();
        Script ownerScript = ScriptBuilder.createOutputScript(owner);
        Sha256Hash prevTx = Sha256Hash.of("fee-cap".getBytes(StandardCharsets.UTF_8));
        String big = NetworkParameters.BIGT_AI_TOKENID_STRING;
        PredictionConfig bigCfg = new PredictionConfig("fee-contract", new BigInteger("1000"), big, "yes-token",
                "no-token", "q?", 1000, 100, 500, BigInteger.TEN, List.of("r1", "r2", "r3"), 2);
        ContractEventInfo info = new ContractEventInfo("fee-contract", BigInteger.TEN, big,
                owner.toAddressString(params), null, null, "{\"action\":\"split\"}");

        // The owner declares 10; the transaction burns 1011 in and returns 1
        // in change: net 1010 = 10 collateral + FEE_DEFAULT.
        BigInteger fund = BigInteger.TEN.add(Coin.FEE_DEFAULT.getValue()).add(BigInteger.ONE);
        Transaction tx = new Transaction(params);
        tx.addInput(Sha256Hash.ZERO_HASH, prevTx, 0, new Script(new byte[] {}));
        tx.addOutput(new Coin(BigInteger.ONE, Utils.HEX.decode(big)), ownerScript);
        tx.setData(info.toByteArray());
        tx.setDataClassName("ContractEventInfo");

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutput(any(), eq(prevTx), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, prevTx, fund, big));

        Event activated = new Event();
        activated.beneficiary = owner.toAddressString(params);
        // collect() records the declared offer before computing the burns.
        activated.declaredOfferTokenid = info.getOfferTokenid();
        activated.declaredCollateral = info.getOfferValue();
        executor.fillBurns(activated, block(tx), store, bigCfg, true);
        assertEquals(BigInteger.TEN, activated.burnCollateral,
                "the attached fee must not be credited as split collateral");

        Event legacy = new Event();
        legacy.beneficiary = owner.toAddressString(params);
        executor.fillBurns(legacy, block(tx), store, bigCfg, false);
        assertEquals(fund.subtract(BigInteger.ONE), legacy.burnCollateral,
                "below activation the historical net burn is preserved for replay");
    }

    /**
     * A declaration that equals the whole burn cannot also pay the required
     * fee. Accepting it would credit the fee as collateral while fee revenue
     * stays zero, so the settlement must reject the split.
     */
    @Test
    void aDeclaredBigOfferCannotAbsorbTheAttachedFee() throws Exception {
        PQKey owner = PQKey.createNew();
        Script ownerScript = ScriptBuilder.createOutputScript(owner);
        Sha256Hash prevTx = Sha256Hash.of("fee-absorbed".getBytes(StandardCharsets.UTF_8));
        String big = NetworkParameters.BIGT_AI_TOKENID_STRING;
        PredictionConfig bigCfg = new PredictionConfig("fee-contract", new BigInteger("1000"), big, "yes-token",
                "no-token", "q?", 1000, 100, 500, BigInteger.TEN, List.of("r1", "r2", "r3"), 2);
        ContractEventInfo info = new ContractEventInfo("fee-contract", BigInteger.TEN, big,
                owner.toAddressString(params), null, null, "{\"action\":\"split\"}");

        // The whole 10 BIG burn is declared as collateral; no fee remains.
        Transaction tx = new Transaction(params);
        tx.addInput(Sha256Hash.ZERO_HASH, prevTx, 0, new Script(new byte[] {}));
        tx.setData(info.toByteArray());
        tx.setDataClassName("ContractEventInfo");

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutput(any(), eq(prevTx), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, prevTx, BigInteger.TEN, big));

        Event e = new Event();
        e.beneficiary = owner.toAddressString(params);
        e.declaredOfferTokenid = info.getOfferTokenid();
        e.declaredCollateral = info.getOfferValue();
        assertThrows(IllegalStateException.class,
                () -> executor.fillBurns(e, block(tx), store, bigCfg, true),
                "the declared collateral must leave the attached fee in the burn");
    }

    /**
     * In a BIG-collateral market an event may declare an outcome token as its
     * offer while still attaching the native BIG fee. The BIG burn is then
     * entirely fee: it must not be refunded as collateral by a failed action
     * (and simultaneously counted as fee revenue).
     */
    @Test
    void anOutcomeDenominatedEventInABigMarketDoesNotRefundItsBigFee() throws Exception {
        PQKey owner = PQKey.createNew();
        Script ownerScript = ScriptBuilder.createOutputScript(owner);
        Sha256Hash prevTx = Sha256Hash.of("outcome-fee".getBytes(StandardCharsets.UTF_8));
        String big = NetworkParameters.BIGT_AI_TOKENID_STRING;
        PredictionConfig bigCfg = new PredictionConfig("fee-contract", new BigInteger("1000"), big, "yes-token",
                "no-token", "q?", 1000, 100, 500, BigInteger.TEN, List.of("r1", "r2", "r3"), 2);
        // The offer is an outcome token, so the BIG net burn is only the fee.
        ContractEventInfo info = new ContractEventInfo("fee-contract", BigInteger.TEN, "yes-token",
                owner.toAddressString(params), null, null, "{\"action\":\"split\"}");

        Transaction tx = new Transaction(params);
        tx.addInput(Sha256Hash.ZERO_HASH, prevTx, 0, new Script(new byte[] {}));
        tx.addOutput(new Coin(BigInteger.ONE, Utils.HEX.decode(big)), ownerScript);
        tx.setData(info.toByteArray());
        tx.setDataClassName("ContractEventInfo");

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutput(any(), eq(prevTx), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, prevTx, new BigInteger("11"), big));

        Event e = new Event();
        e.beneficiary = owner.toAddressString(params);
        e.payoutScript = ownerScript.getProgram();
        e.action = "split";
        e.declaredOfferTokenid = info.getOfferTokenid();
        e.declaredCollateral = info.getOfferValue();
        executor.fillBurns(e, block(tx), store, bigCfg, true);
        assertEquals(BigInteger.ZERO, e.burnCollateral,
                "the native BIG fee is neither collateral nor refundable");

        // The market is uninitialized, so the split cannot apply and the
        // refund path runs. It must not pay the fee back as collateral.
        PredictionState uninitialized = PredictionState.fresh();
        TreeMap<String, TreeMap<String, BigInteger>> payouts = new TreeMap<>();
        assertFalse(executor.applyEvent(uninitialized, bigCfg, e, payouts, 1, true, d -> true));
        assertFalse(payouts.getOrDefault(owner.toAddressString(params), new TreeMap<>()).containsKey(big),
                "a failed event must not refund the attached fee as collateral");
    }

    /**
     * When collateral itself is not BIG there is no native fee to separate.
     * Capping the burn at a smaller declared offer would destroy real
     * collateral, so the verified burn must win.
     */
    @Test
    void nonBigCollateralIsNotTruncatedByASmallerDeclaredOffer() throws Exception {
        PQKey owner = PQKey.createNew();
        Script ownerScript = ScriptBuilder.createOutputScript(owner);
        Sha256Hash prevTx = Sha256Hash.of("nonbig-collateral".getBytes(StandardCharsets.UTF_8));
        String coll = "cc0d";
        PredictionConfig nonBigCfg = new PredictionConfig("contract", new BigInteger("1000"), coll, "yes-token",
                "no-token", "q?", 1000, 100, 500, BigInteger.TEN, List.of("r1", "r2", "r3"), 2);

        // 12 collateral burned but only 10 declared.
        Transaction tx = new Transaction(params);
        tx.addInput(Sha256Hash.ZERO_HASH, prevTx, 0, new Script(new byte[] {}));
        tx.setData(new ContractEventInfo("contract", BigInteger.TEN, coll,
                owner.toAddressString(params), null, null, "{\"action\":\"split\"}").toByteArray());
        tx.setDataClassName("ContractEventInfo");

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutput(any(), eq(prevTx), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, prevTx, new BigInteger("12"), coll));

        Event e = new Event();
        e.beneficiary = owner.toAddressString(params);
        e.declaredOfferTokenid = coll;
        e.declaredCollateral = BigInteger.TEN;
        executor.fillBurns(e, block(tx), store, nonBigCfg, true);
        assertEquals(new BigInteger("12"), e.burnCollateral,
                "a non-BIG collateral burn has no fee component and must not be truncated");
    }

    @Test
    void beneficiaryMustHaveSignedTheEventTransaction() throws Exception {
        PQKey signer = PQKey.createNew();
        PQKey attacker = PQKey.createNew();
        Sha256Hash prevTx = Sha256Hash.of("prev-auth".getBytes(StandardCharsets.UTF_8));
        Script ownerScript = ScriptBuilder.createOutputScript(signer);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutput(any(), eq(prevTx), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, prevTx));

        Event spoofed = new Event();
        spoofed.beneficiary = signer.toAddressString(params);
        executor.fillBurns(spoofed, block(eventTransaction(attacker, prevTx, ownerScript, false)), store, cfg, true);
        executor.authenticate(spoofed, block(eventTransaction(attacker, prevTx, ownerScript, false)), store, params);
        assertFalse(spoofed.authenticated, "a named public key is not proof: the signature must verify");
        assertNull(spoofed.payoutScript);

        Event honest = new Event();
        honest.beneficiary = signer.toAddressString(params);
        executor.fillBurns(honest, block(eventTransaction(signer, prevTx, ownerScript, true)), store, cfg, true);
        executor.authenticate(honest, block(eventTransaction(signer, prevTx, ownerScript, true)), store, params);
        assertTrue(honest.authenticated);
        assertArrayEquals(ScriptBuilder.createOutputScript(signer).getProgram(), honest.payoutScript,
                "the payout destination is derived from the verified key");
    }

    @Test
    void inputsOfOtherTransactionsDoNotAuthorizeTheEvent() throws Exception {
        PQKey signer = PQKey.createNew();
        Sha256Hash eventPrevTx = Sha256Hash.of("event-prev".getBytes(StandardCharsets.UTF_8));
        Sha256Hash otherPrevTx = Sha256Hash.of("other-prev".getBytes(StandardCharsets.UTF_8));
        Script ownerScript = ScriptBuilder.createOutputScript(signer);

        // Transaction zero (carries the payload) spends an output owned by
        // someone else and is unsigned; the same key signs only transaction one.
        Transaction payloadTx = new Transaction(params);
        payloadTx.addInput(Sha256Hash.ZERO_HASH, eventPrevTx, 0, new Script(new byte[] {}));
        payloadTx.getInputs().get(0).setScriptSig(
                new ScriptBuilder().data(new byte[] { 9, 9, 9, 9 }).data(PQKey.createNew().getPubKey()).build());
        Transaction siblingTx = eventTransaction(signer, otherPrevTx, ownerScript, true);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutput(any(), eq(eventPrevTx), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, eventPrevTx));
        when(store.getTransactionOutput(any(), eq(otherPrevTx), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, otherPrevTx));

        Event e = new Event();
        e.beneficiary = signer.toAddressString(params);
        Block b = block(payloadTx, siblingTx);
        executor.fillBurns(e, b, store, cfg, true);
        executor.authenticate(e, b, store, params);
        assertFalse(e.authenticated, "an input in a sibling transaction must not authorize the event");
    }

    @Test
    void stablecoinCollateralAndOutcomeTokensAreRejected() throws Exception {
        Token collateral = stablecoinToken("coll-token");
        Sha256Hash tokenBlock = Sha256Hash.of("coll-token-block".getBytes(StandardCharsets.UTF_8));
        collateral.setBlockHash(tokenBlock);
        Sha256Hash beacon = Sha256Hash.of("coll-token-beacon".getBytes(StandardCharsets.UTF_8));
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID("coll-token")).thenReturn(List.of(collateral));
        when(store.getConfirmingBeacon(tokenBlock)).thenReturn(beacon);
        when(store.getRewardChainLength(beacon)).thenReturn(1L);
        when(store.getRewardConfirmedAtHeight(1L))
                .thenReturn(new TXReward(beacon, true, false, Sha256Hash.ZERO_HASH, null, 1L));

        assertThrows(IllegalStateException.class, () -> executor.enforceCollateralPolicy(store, cfg, 10, params));

        // Native BIG collateral is unaffected.
        PredictionConfig bigCfg = new PredictionConfig("contract", new BigInteger("1000"),
                NetworkParameters.BIGT_AI_TOKENID_STRING, "yes-token", "no-token", "q?", 1000, 100, 500,
                BigInteger.TEN, List.of("r1", "r2", "r3"), 2);
        executor.enforceCollateralPolicy(store, bigCfg, 10, params);
    }

    @Test
    void aSettlementWithNoDestinationFailsInsteadOfDroppingThePayout() throws Exception {
        TreeMap<String, TreeMap<String, BigInteger>> payouts = new TreeMap<>();
        TreeMap<String, BigInteger> byToken = new TreeMap<>();
        byToken.put("aa", BigInteger.TEN);
        // A PQ identity that is not base58-decodable and has no recorded script.
        payouts.put("00" + "11".repeat(34), byToken);
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Contractresult first = Contractresult.firstContractresult();
        assertThrows(IllegalStateException.class, () -> {
            try {
                executor.createPayoutTransaction(params, block, payouts, new TreeMap<>(), true, store, first,
                        "contract", PredictionState.fresh());
            } catch (net.bigtai.exception.BlockStoreException e) {
                throw new RuntimeException(e);
            }
        });
        // Legacy settlements keep the historical warn-and-skip.
        executor.createPayoutTransaction(params, block, payouts, new TreeMap<>(), false, store, first, "contract",
                PredictionState.fresh());
    }

    @Test
    void aConfirmedCancellationIsHonouredWhenTheTargetSettlesInALaterBeacon() throws Exception {
        PQKey owner = PQKey.createNew();
        Script ownerScript = ScriptBuilder.createOutputScript(owner);
        Sha256Hash prevTx = Sha256Hash.of("deferred-cancel".getBytes(StandardCharsets.UTF_8));
        BigInteger collateral = new BigInteger("10");

        ContractEventInfo info = new ContractEventInfo();
        info.setContractTokenid("contract");
        info.setBeneficiaryAddress(owner.toAddressString(params));
        info.setOfferTokenid("aa");
        info.setOfferValue(collateral);
        info.setOfferSystem("{\"action\":\"split\"}");
        Block target = block(eventTransaction(owner, prevTx, ownerScript, true, info));
        Block cancel = block(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
                cancelTransaction(owner, target.getHash()));

        ContractBlockStore store = mock(ContractBlockStore.class);
        when(store.getTransactionOutput(any(), eq(prevTx), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, prevTx));
        // The cancellation settled in an earlier beacon; only the target is
        // referenced now.
        when(store.getContractEventCancelBlockHashes(target.getHash()))
                .thenReturn(List.of(cancel.getHash()));
        when(store.getBlockEvaluationsByhashs(cancel.getHash()))
                .thenReturn(BlockEvaluation.build(cancel.getHash(), 0, 10, 0, 0, 2, true));
        ContractConnectSupport support = mock(ContractConnectSupport.class);
        when(support.getBlock(target.getHash(), store)).thenReturn(target);
        when(support.getBlock(cancel.getHash(), store)).thenReturn(cancel);

        PredictionConfig splitCfg = new PredictionConfig("contract", new BigInteger("1000"), "aa", "bb", "cc",
                "q?", 0, 100, 500, BigInteger.TEN, List.of("r1", "r2", "r3"), 2);
        java.util.List<Event> events = executor.collect(support, store, java.util.Set.of(target.getHash()),
                splitCfg, params, true);
        assertEquals(1, events.size());
        assertEquals("cancel-refund", events.get(0).action);
        TreeMap<String, TreeMap<String, BigInteger>> payouts = new TreeMap<>();
        executor.applyEvent(PredictionState.fresh(), splitCfg, events.get(0), payouts, 1, true);
        assertEquals(collateral, payouts.get(owner.toAddressString(params)).get("aa"));
    }

    @Test
    void persistedCancellationUsesBranchVerdictNotLocalSolid() throws Exception {
        PQKey owner = PQKey.createNew();
        Script ownerScript = ScriptBuilder.createOutputScript(owner);
        Sha256Hash prevTx = Sha256Hash.of("branch-verdict-cancel".getBytes(StandardCharsets.UTF_8));
        BigInteger collateral = new BigInteger("10");
        ContractEventInfo info = new ContractEventInfo();
        info.setContractTokenid("contract");
        info.setBeneficiaryAddress(owner.toAddressString(params));
        info.setOfferTokenid("aa");
        info.setOfferValue(collateral);
        info.setOfferSystem("{\"action\":\"split\"}");
        Block target = block(eventTransaction(owner, prevTx, ownerScript, true, info));
        Block cancel = block(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
                cancelTransaction(owner, target.getHash()));
        PredictionConfig splitCfg = new PredictionConfig("contract", new BigInteger("1000"), "aa", "bb", "cc",
                "q?", 0, 100, 500, BigInteger.TEN, List.of("r1", "r2", "r3"), 2);

        for (boolean accepted : new boolean[] { true, false }) {
            Sha256Hash rewardParent = Sha256Hash.of(("branch-verdict-" + accepted)
                    .getBytes(StandardCharsets.UTF_8));
            ContractBlockStore parked = cancelStore(ownerScript, prevTx, target, cancel, -1L);
            ContractBlockStore solid = cancelStore(ownerScript, prevTx, target, cancel, 2L);
            ReferenceVerdicts.Result parkedVerdict = branchVerdict(parked, cancel.getHash(), rewardParent,
                    accepted);
            ReferenceVerdicts.Result solidVerdict = branchVerdict(solid, cancel.getHash(), rewardParent,
                    accepted);
            assertEquals(accepted, parkedVerdict.isAccepted(cancel.getHash()));
            assertEquals(accepted, solidVerdict.isAccepted(cancel.getHash()));
            assertEquals(!accepted, parkedVerdict.isVetoed(cancel.getHash()));
            assertEquals(!accepted, solidVerdict.isVetoed(cancel.getHash()));

            List<Event> parkedEvents = executor.collect(supportFor(parked, target, cancel), parked,
                    java.util.Set.of(target.getHash()), splitCfg, params, true, parkedVerdict);
            List<Event> solidEvents = executor.collect(supportFor(solid, target, cancel), solid,
                    java.util.Set.of(target.getHash()), splitCfg, params, true, solidVerdict);
            assertEquals(1, parkedEvents.size());
            assertEquals(1, solidEvents.size());
            assertEquals(parkedEvents.get(0).action, solidEvents.get(0).action,
                    "both stores must execute or skip the event identically");
            assertEquals(accepted ? "cancel-refund" : "split", parkedEvents.get(0).action);
        }
    }

    private ContractBlockStore cancelStore(Script ownerScript, Sha256Hash prevTx, Block target, Block cancel,
            long solid) throws Exception {
        ContractBlockStore store = mock(ContractBlockStore.class);
        when(store.getTransactionOutput(any(), eq(prevTx), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, prevTx));
        when(store.getContractEventCancelBlockHashes(target.getHash()))
                .thenReturn(List.of(cancel.getHash()));
        when(store.getBlockEvaluationsByhashs(cancel.getHash()))
                .thenReturn(BlockEvaluation.build(cancel.getHash(), 0, 10, 0, 0, solid, true));
        return store;
    }

    private ContractConnectSupport supportFor(BlockStoreInterface store, Block target, Block cancel)
            throws Exception {
        ContractConnectSupport support = mock(ContractConnectSupport.class);
        when(support.getBlock(target.getHash(), store)).thenReturn(target);
        when(support.getBlock(cancel.getHash(), store)).thenReturn(cancel);
        return support;
    }

    private ReferenceVerdicts.Result branchVerdict(BlockStoreInterface store, Sha256Hash hash,
            Sha256Hash rewardParent, boolean accepted) throws Exception {
        String entry = (accepted ? "A|" : "L|") + hash + "\n";
        String summaryKey = "sum|" + Utils.HEX.encode(rewardParent.getBytes());
        when(store.getPosState(eq(ReferenceVerdicts.OUTCOME_SERVICE), eq(summaryKey)))
                .thenReturn(ReferenceVerdicts.frameSummary("B|1\n" + entry));
        return ReferenceVerdicts.evaluate(10L, List.of(hash), store, null, rewardParent, rewardParent);
    }

    @Test
    void aMissingConfirmedCancellationBodyDefersSettlement() throws Exception {
        PQKey owner = PQKey.createNew();
        Script ownerScript = ScriptBuilder.createOutputScript(owner);
        Sha256Hash prevTx = Sha256Hash.of("missing-cancel-body".getBytes(StandardCharsets.UTF_8));
        ContractEventInfo info = new ContractEventInfo();
        info.setContractTokenid("contract");
        info.setBeneficiaryAddress(owner.toAddressString(params));
        info.setOfferTokenid("aa");
        info.setOfferValue(BigInteger.TEN);
        info.setOfferSystem("{\"action\":\"split\"}");
        Block target = block(eventTransaction(owner, prevTx, ownerScript, true, info));
        Sha256Hash missingCancel = Sha256Hash.of("missing-cancel-block".getBytes(StandardCharsets.UTF_8));

        ContractBlockStore store = mock(ContractBlockStore.class);
        when(store.getTransactionOutput(any(), eq(prevTx), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, prevTx));
        when(store.getContractEventCancelBlockHashes(target.getHash()))
                .thenReturn(List.of(missingCancel));
        when(store.getBlockEvaluationsByhashs(missingCancel))
                .thenReturn(BlockEvaluation.build(missingCancel, 0, 10, 0, 0, 2, true));
        ContractConnectSupport support = mock(ContractConnectSupport.class);
        when(support.getBlock(target.getHash(), store)).thenReturn(target);
        when(support.getBlock(missingCancel, store)).thenReturn(null);

        PredictionConfig splitCfg = new PredictionConfig("contract", new BigInteger("1000"), "aa", "bb", "cc",
                "q?", 0, 100, 500, BigInteger.TEN, List.of("r1", "r2", "r3"), 2);
        assertThrows(net.bigtai.exception.VerificationException.MissingDependencyException.class,
                () -> executor.collect(support, store, java.util.Set.of(target.getHash()), splitCfg, params, true));
    }

    @Test
    void aPersistedCancellationConfirmedAtARealHeightAcquiresAuthority() throws Exception {
        PQKey owner = PQKey.createNew();
        Script ownerScript = ScriptBuilder.createOutputScript(owner);
        Sha256Hash prevTx = Sha256Hash.of("pre-activation-cancel".getBytes(StandardCharsets.UTF_8));
        ContractEventInfo info = new ContractEventInfo();
        info.setContractTokenid("contract");
        info.setBeneficiaryAddress(owner.toAddressString(params));
        info.setOfferTokenid("aa");
        info.setOfferValue(BigInteger.TEN);
        info.setOfferSystem("{\"action\":\"split\"}");
        Block target = block(eventTransaction(owner, prevTx, ownerScript, true, info));
        Block cancel = block(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
                cancelTransaction(owner, target.getHash()));

        // D3/F7: hardening binds from block 0, so a later "activation height"
        // in the parameter object has no effect. A cancellation confirmed at a
        // real (non-negative) height is authoritative.
        OrderMatchL1Params activatedAt100 = new OrderMatchL1Params();
        activatedAt100.setHardeningChainlength(100);
        ContractBlockStore store = mock(ContractBlockStore.class);
        when(store.getTransactionOutput(any(), eq(prevTx), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, prevTx));
        when(store.getContractEventCancelBlockHashes(target.getHash()))
                .thenReturn(List.of(cancel.getHash()));
        // Confirmed at height 50 — below the stale parameter's height, which no
        // longer selects a legacy rule.
        when(store.getBlockEvaluationsByhashs(cancel.getHash()))
                .thenReturn(BlockEvaluation.build(cancel.getHash(), 0, 50, 0, 0, 2, true));
        ContractConnectSupport support = mock(ContractConnectSupport.class);
        when(support.getBlock(target.getHash(), store)).thenReturn(target);
        when(support.getBlock(cancel.getHash(), store)).thenReturn(cancel);

        PredictionConfig splitCfg = new PredictionConfig("contract", new BigInteger("1000"), "aa", "bb", "cc",
                "q?", 0, 100, 500, BigInteger.TEN, List.of("r1", "r2", "r3"), 2);
        java.util.List<Event> events = executor.collect(support, store, java.util.Set.of(target.getHash()),
                splitCfg, activatedAt100, true);
        assertEquals("cancel-refund", events.get(0).action,
                "a confirmed cancellation is authoritative at every real chain height");

        // Only an UNKNOWN (negative) chainlength still defers the cancellation.
        when(store.getBlockEvaluationsByhashs(cancel.getHash()))
                .thenReturn(BlockEvaluation.build(cancel.getHash(), 0, -1, 0, 0, 2, true));
        java.util.List<Event> unknown = executor.collect(support, store, java.util.Set.of(target.getHash()),
                splitCfg, activatedAt100, true);
        assertEquals("split", unknown.get(0).action,
                "an unknown chainlength must not let a persisted cancellation acquire authority");
    }

    @Test
    void aPersistedCancellationWithoutCommittedAuthorizationIsIgnored() throws Exception {
        PQKey owner = PQKey.createNew();
        Script ownerScript = ScriptBuilder.createOutputScript(owner);
        Sha256Hash prevTx = Sha256Hash.of("uncommitted-cancel".getBytes(StandardCharsets.UTF_8));
        ContractEventInfo info = new ContractEventInfo();
        info.setContractTokenid("contract");
        info.setBeneficiaryAddress(owner.toAddressString(params));
        info.setOfferTokenid("aa");
        info.setOfferValue(BigInteger.TEN);
        info.setOfferSystem("{\"action\":\"split\"}");
        Block target = block(eventTransaction(owner, prevTx, ownerScript, true, info));
        Block cancel = block(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
                legacyCancelTransaction(owner, target.getHash()));

        ContractBlockStore store = mock(ContractBlockStore.class);
        when(store.getTransactionOutput(any(), eq(prevTx), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, prevTx));
        when(store.getContractEventCancelBlockHashes(target.getHash()))
                .thenReturn(List.of(cancel.getHash()));
        when(store.getBlockEvaluationsByhashs(cancel.getHash()))
                .thenReturn(BlockEvaluation.build(cancel.getHash(), 0, 10, 0, 0, 2, true));
        ContractConnectSupport support = mock(ContractConnectSupport.class);
        when(support.getBlock(target.getHash(), store)).thenReturn(target);
        when(support.getBlock(cancel.getHash(), store)).thenReturn(cancel);

        PredictionConfig splitCfg = new PredictionConfig("contract", new BigInteger("1000"), "aa", "bb", "cc",
                "q?", 0, 100, 500, BigInteger.TEN, List.of("r1", "r2", "r3"), 2);
        java.util.List<Event> events = executor.collect(support, store, java.util.Set.of(target.getHash()),
                splitCfg, params, true);
        assertEquals("split", events.get(0).action,
                "authorization outside the committed payload must not suppress the event");
    }

    @Test
    void payoutHashCommitsToTheContractIdUnderActivation() throws Exception {
        TreeMap<String, TreeMap<String, BigInteger>> payouts = new TreeMap<>();
        TreeMap<String, BigInteger> byToken = new TreeMap<>();
        byToken.put("aa", BigInteger.TEN);
        payouts.put("owner", byToken);
        TreeMap<String, byte[]> scripts = new TreeMap<>();
        scripts.put("owner", new byte[] { (byte) 0x51 }); // OP_TRUE
        Block beacon = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Contractresult first = Contractresult.firstContractresult();

        Transaction a = executor.createPayoutTransaction(params, beacon, payouts, scripts, true, store, first,
                "contract-a", PredictionState.fresh());
        Transaction b = executor.createPayoutTransaction(params, beacon, payouts, scripts, true, store, first,
                "contract-b", PredictionState.fresh());
        assertNotEquals(a.getHash(), b.getHash(),
                "two markets refunding the same owner must not share one UTXO outpoint");

        // Below activation the historical payout hash is preserved.
        Transaction legacyA = executor.createPayoutTransaction(params, beacon, payouts, scripts, false, store,
                first, "contract-a", PredictionState.fresh());
        Transaction legacyB = executor.createPayoutTransaction(params, beacon, payouts, scripts, false, store,
                first, "contract-b", PredictionState.fresh());
        assertEquals(legacyA.getHash(), legacyB.getHash());
    }

    @Test
    void deferredObligationRecoversItsDestinationFromVerifiedHistory() throws Exception {
        PQKey proposer = PQKey.createNew();
        Sha256Hash prevTx = Sha256Hash.of("hist-prev".getBytes(StandardCharsets.UTF_8));
        Script ownerScript = ScriptBuilder.createOutputScript(proposer);
        ContractEventInfo info = new ContractEventInfo();
        info.setContractTokenid("contract");
        info.setBeneficiaryAddress(proposer.toAddressString(params));
        info.setOfferTokenid("aa");
        info.setOfferValue(BigInteger.ONE);
        info.setOfferSystem("{\"action\":\"resolve\"}");
        Transaction eventTx = eventTransaction(proposer, prevTx, ownerScript, true, info);
        Block eventBlock = block(eventTx);
        Sha256Hash eventHash = eventBlock.getHash();

        ContractBlockStore store = mock(ContractBlockStore.class);
        when(store.getTransactionOutput(any(), eq(prevTx), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, prevTx));
        when(store.get(eventHash)).thenReturn(eventBlock);

        ContractExecutionResult exec = new ContractExecutionResult("contract", Sha256Hash.ZERO_HASH,
                new Transaction(params), Sha256Hash.ZERO_HASH, new java.util.HashSet<>(), new java.util.HashSet<>(),
                0, null, java.util.Set.of(eventHash), 5);
        Sha256Hash resultKey = Sha256Hash.of("result-key".getBytes(StandardCharsets.UTF_8));
        Contractresult prevResult = new Contractresult(resultKey, true, false, Sha256Hash.ZERO_HASH, null,
                exec.toByteArray(), "contract", 5, 5, 0);
        when(store.getContractresult(resultKey)).thenReturn(prevResult);

        // The pre-activation checkpoint has no payout-script map, and the
        // proposer is not in this beacon: the destination must come from the
        // historical event block.
        TreeMap<String, TreeMap<String, BigInteger>> payouts = new TreeMap<>();
        TreeMap<String, BigInteger> byToken = new TreeMap<>();
        byToken.put("aa", BigInteger.TEN);
        payouts.put(proposer.toAddressString(params), byToken);
        PredictionState state = PredictionState.fresh();
        Block beacon = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);

        Transaction tx = executor.createPayoutTransaction(params, beacon, payouts, new TreeMap<>(), true, store,
                prevResult, "contract", state);
        assertEquals(1, tx.getOutputs().size());
        assertArrayEquals(ownerScript.getProgram(), tx.getOutputs().get(0).getScriptPubKey().getProgram());
        assertTrue(state.payoutScripts.containsKey(proposer.toAddressString(params)));
    }

    @Test
    void hardeningHeightComesFromTheBeaconNotTheExecutionCount() throws Exception {
        // A market created after activation has an execution count of 0/1 while
        // the chain is far past the activation height. The rules must key on
        // the confirming beacon's RewardInfo chainlength.
        Block beacon = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction rewardTx = new Transaction(params);
        rewardTx.setDataClassName("RewardInfo");
        rewardTx.setData(new net.bigtai.core.RewardInfo(Sha256Hash.ZERO_HASH,
                new java.util.HashSet<>(), 500L).toByteArray());
        beacon.addTransaction(rewardTx);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getRewardChainLength(beacon.getHash())).thenReturn(0L);
        assertEquals(500L, PredictionContractExecutor.beaconChainlength(beacon, store));

        // A re-adopted beacon uses the stored (higher) reward chainlength — the
        // same value ServiceVerifyReward hands to confirmation.
        when(store.getRewardChainLength(beacon.getHash())).thenReturn(600L);
        assertEquals(600L, PredictionContractExecutor.beaconChainlength(beacon, store));
    }

    @Test
    void cancellationMustBeAuthorizedByTheTargetEventsOwner() throws Exception {
        PQKey owner = PQKey.createNew();
        PQKey attacker = PQKey.createNew();
        Script ownerScript = ScriptBuilder.createOutputScript(owner);

        // The funded event a cancellation would suppress.
        Sha256Hash targetPrev = Sha256Hash.of("cancel-target".getBytes(StandardCharsets.UTF_8));
        ContractEventInfo info = new ContractEventInfo();
        info.setContractTokenid("contract");
        info.setBeneficiaryAddress(owner.toAddressString(params));
        info.setOfferTokenid("aa");
        info.setOfferValue(BigInteger.ONE);
        info.setOfferSystem("{\"action\":\"redeem\"}");
        Block target = block(eventTransaction(owner, targetPrev, ownerScript, true, info));

        Block authorized = block(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
                cancelTransaction(owner, target.getHash()));
        // dataSignature is outside the block hash: changing it must not change
        // the consensus decision, which reads the committed payload.
        authorized.getTransactions().get(0).setDataSignature(new byte[] { 1, 2, 3 });
        Block spoofed = block(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
                cancelTransaction(attacker, target.getHash()));
        Block uncommitted = block(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
                legacyCancelTransaction(owner, target.getHash()));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(target.getHash())).thenReturn(target);
        when(store.getTokenID("contract")).thenReturn(List.of(predictionToken()));
        when(store.getTransactionOutput(any(), eq(targetPrev), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, targetPrev));

        ServiceBase base = mock(ServiceBase.class);
        when(base.getNetworkParameters()).thenReturn(params);
        PredictionContractEventCancelHandler handler = new PredictionContractEventCancelHandler();

        assertTrue(handler.checkPreConfirm(SolidityContext.builder().block(authorized).store(store).base(base)
                .chainlength(10).build()), "the target owner may cancel its own event");
        assertFalse(handler.checkPreConfirm(SolidityContext.builder().block(spoofed).store(store).base(base)
                .chainlength(10).build()), "a third party must not suppress the owner's funded event");
        assertFalse(handler.checkPreConfirm(SolidityContext.builder().block(uncommitted).store(store).base(base)
                .chainlength(10).build()),
                "an authorization outside the hashed payload must not decide consensus");
    }

    @Test
    void anUnauthenticatedCreateIsRejectedBeforeItCanLockTokens() throws Exception {
        PQKey owner = PQKey.createNew();
        PQKey attacker = PQKey.createNew();
        Script ownerScript = ScriptBuilder.createOutputScript(owner);
        Sha256Hash prevTx = Sha256Hash.of("unauth-create".getBytes(StandardCharsets.UTF_8));

        ContractEventInfo info = new ContractEventInfo("contract", BigInteger.TEN, "aa",
                owner.toAddressString(params), null, null, "{\"action\":\"create\"}");
        Block spoofed = block(eventTransaction(attacker, prevTx, ownerScript, true, info));
        Block honest = block(eventTransaction(owner, prevTx, ownerScript, true, info));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID("contract")).thenReturn(List.of(predictionMarketToken()));
        when(store.getTokenID("yes-token")).thenReturn(List.of(outcomeToken("yes-token")));
        when(store.getTokenID("no-token")).thenReturn(List.of(outcomeToken("no-token")));
        when(store.getUserDataListWithBlocktypePubKeyList(anyInt(), anyList())).thenReturn(List.of());
        when(store.getTransactionOutput(any(), eq(prevTx), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, prevTx));

        ServiceBase base = mock(ServiceBase.class);
        when(base.getNetworkParameters()).thenReturn(params);
        PredictionContractEventHandler handler = new PredictionContractEventHandler();

        assertFalse(handler.checkPreConfirm(SolidityContext.builder().block(spoofed).store(store).base(base)
                .chainlength(10).build()),
                "create escrows tokens and needs a recoverable refund destination");
        assertTrue(handler.checkPreConfirm(SolidityContext.builder().block(honest).store(store).base(base)
                .chainlength(10).build()));
    }

    /**
     * H-A: the mempool rejects a BIG event whose burn does not cover the
     * declared collateral plus the fee, but a block sent straight over p2p
     * used to reach settlement, throw there and abort every event in the
     * beacon. Pre-confirm must apply the same rule before the inputs are spent.
     */
    @Test
    void anUnderfundedBigCollateralEventIsVetoedBeforeSettlement() throws Exception {
        PQKey owner = PQKey.createNew();
        Script ownerScript = ScriptBuilder.createOutputScript(owner);
        Sha256Hash prevTx = Sha256Hash.of("underfunded".getBytes(StandardCharsets.UTF_8));
        String big = NetworkParameters.BIGT_AI_TOKENID_STRING;
        ContractEventInfo info = new ContractEventInfo("contract", BigInteger.TEN, big,
                owner.toAddressString(params), null, null, "{\"action\":\"split\"}");
        Block event = block(eventTransaction(owner, prevTx, ownerScript, true, info));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID("contract")).thenReturn(List.of(predictionMarketToken()));
        when(store.getTokenID("yes-token")).thenReturn(List.of(outcomeToken("yes-token")));
        when(store.getTokenID("no-token")).thenReturn(List.of(outcomeToken("no-token")));
        when(store.getUserDataListWithBlocktypePubKeyList(anyInt(), anyList())).thenReturn(List.of());
        ServiceBase base = mock(ServiceBase.class);
        when(base.getNetworkParameters()).thenReturn(params);
        PredictionContractEventHandler handler = new PredictionContractEventHandler();

        // Burns exactly the declared 10: nothing is left for the fee.
        when(store.getTransactionOutput(any(), eq(prevTx), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, prevTx, BigInteger.TEN, big));
        assertFalse(handler.checkPreConfirm(SolidityContext.builder().block(event).store(store).base(base)
                .chainlength(10).build()), "the declared collateral must leave the fee in the burn");

        // Declared 10 plus the fee: admitted.
        when(store.getTransactionOutput(any(), eq(prevTx), anyLong())).thenReturn(prevOut("addr", ownerScript,
                prevTx, BigInteger.TEN.add(Coin.FEE_DEFAULT.getValue()), big));
        assertTrue(handler.checkPreConfirm(SolidityContext.builder().block(event).store(store).base(base)
                .chainlength(10).build()));
    }

    @Test
    void predictionEventBlocksMustContainExactlyOneTransaction() {
        Block block = block(BlockType.BLOCKTYPE_CONTRACT_EVENT, new Transaction(params), new Transaction(params));
        PredictionContractEventHandler handler = new PredictionContractEventHandler();
        assertThrows(net.bigtai.exception.VerificationException.InvalidTransactionDataException.class,
                () -> handler.checkFull(SolidityContext.builder().block(block).throwExceptions(true).build()),
                "multiple prediction actions in one block would attribute every burn to tx zero's beneficiary");
    }

    /**
     * M-F: a node that lacked the cancel's target used to accept (and spend)
     * the cancel while a node holding the target vetoed it. The target is now
     * a solidity dependency, and pre-confirm never decides without it.
     */
    @Test
    void aCancelWhoseTargetIsAbsentIsNotSolidAndIsNeverDecided() throws Exception {
        PQKey owner = PQKey.createNew();
        Sha256Hash absent = Sha256Hash.of("absent-target".getBytes(StandardCharsets.UTF_8));
        Block cancel = block(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL, cancelTransaction(owner, absent));
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        ServiceBase base = mock(ServiceBase.class);
        when(base.getNetworkParameters()).thenReturn(params);
        PredictionContractEventCancelHandler handler = new PredictionContractEventCancelHandler();

        SolidityState state = handler.checkFull(SolidityContext.builder().block(cancel).store(store)
                .chainlength(-1).build());
        assertEquals(SolidityState.State.MissingPredecessor, state.getState());
        assertEquals(absent, state.getMissingDependency());
        assertThrows(net.bigtai.exception.VerificationException.MissingDependencyException.class,
                () -> handler.checkPreConfirm(SolidityContext.builder().block(cancel).store(store).base(base)
                        .chainlength(10).build()));
    }

    @Test
    void predictionCancellationBlocksMustContainOneTransaction() throws Exception {
        PQKey owner = PQKey.createNew();
        Block block = block(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
                cancelTransaction(owner, Sha256Hash.of("cancel-target-a".getBytes(StandardCharsets.UTF_8))),
                cancelTransaction(owner, Sha256Hash.of("cancel-target-b".getBytes(StandardCharsets.UTF_8))));
        PredictionContractEventCancelHandler handler = new PredictionContractEventCancelHandler();
        assertThrows(net.bigtai.exception.VerificationException.InvalidTransactionDataException.class,
                () -> handler.checkFull(SolidityContext.builder().block(block).chainlength(10)
                        .throwExceptions(true).build()),
                "two cancellations in one block would suppress only tx zero's target");
        ServiceBase base = mock(ServiceBase.class);
        when(base.getNetworkParameters()).thenReturn(params);
        assertFalse(handler.checkPreConfirm(SolidityContext.builder().block(block)
                .store(mock(BlockStoreInterface.class)).base(base).chainlength(10).build()),
                "confirmation must reject a multi-cancellation block before any target is suppressed");
    }

    @Test
    void missingPayoutHistoryIsRetryableNotAnAbsentDestination() throws Exception {
        Sha256Hash resultKey = Sha256Hash.of("payout-history-result".getBytes(StandardCharsets.UTF_8));
        Sha256Hash eventHash = Sha256Hash.of("payout-history-event".getBytes(StandardCharsets.UTF_8));
        ContractExecutionResult exec = new ContractExecutionResult("contract", Sha256Hash.ZERO_HASH,
                new Transaction(params), Sha256Hash.ZERO_HASH, java.util.Set.of(), java.util.Set.of(), 0L, null,
                java.util.Set.of(eventHash), 5);
        Contractresult prev = new Contractresult(resultKey, true, false, Sha256Hash.ZERO_HASH, null,
                exec.toByteArray(), "contract", 5, 5, 0);

        ContractBlockStore missingBody = mock(ContractBlockStore.class);
        when(missingBody.getContractresult(resultKey)).thenReturn(prev);
        when(missingBody.get(eventHash)).thenReturn(null);
        assertThrows(net.bigtai.exception.VerificationException.MissingDependencyException.class,
                () -> executor.recoverPayoutScript(missingBody, prev, "beneficiary", params),
                "a missing referenced body must defer, not imply no destination");

        ContractBlockStore missingPredecessor = mock(ContractBlockStore.class);
        when(missingPredecessor.getContractresult(resultKey)).thenReturn(Contractresult.firstContractresult());
        assertThrows(net.bigtai.exception.VerificationException.MissingDependencyException.class,
                () -> executor.recoverPayoutScript(missingPredecessor, prev, "beneficiary", params),
                "a missing checkpoint must defer, not imply no destination");
    }

    @Test
    void p2pkhPayoutScriptMatchesTheConfiguredAddressAndP2shIsRejected() throws Exception {
        Block beacon = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Contractresult first = Contractresult.firstContractresult();

        String p2pkh = new net.bigtai.core.ECKey().toAddress(params).toBase58();
        TreeMap<String, TreeMap<String, BigInteger>> payouts = new TreeMap<>();
        TreeMap<String, BigInteger> byToken = new TreeMap<>();
        byToken.put("aa", BigInteger.TEN);
        payouts.put(p2pkh, byToken);
        assertTrue(PredictionContractExecutor.isBase58Address(params, p2pkh));
        Transaction tx = executor.createPayoutTransaction(params, beacon, payouts, new TreeMap<>(), true, store,
                first, "contract", PredictionState.fresh());
        assertEquals(1, tx.getOutputs().size());
        assertArrayEquals(
                ScriptBuilder.createOutputScript(Address.fromBase58(params, p2pkh)).getProgram(),
                tx.getOutputs().get(0).getScriptPubKey().getProgram(),
                "the output script is the configured P2PKH address, not a substituted one");

        String p2sh = Address.fromP2SHHash(params, new byte[20]).toBase58();
        assertFalse(PredictionContractExecutor.isBase58Address(params, p2sh));
        TreeMap<String, TreeMap<String, BigInteger>> p2shPayouts = new TreeMap<>();
        p2shPayouts.put(p2sh, byToken);
        assertThrows(IllegalStateException.class, () -> executor.createPayoutTransaction(params, beacon,
                p2shPayouts, new TreeMap<>(), true, store, first, "contract", PredictionState.fresh()));
    }

    @Test
    void configuredBase58DestinationIsUsedWithoutWalkingHistory() throws Exception {
        Block beacon = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        ContractBlockStore store = mock(ContractBlockStore.class);
        Sha256Hash checkpoint = Sha256Hash.of("payout-checkpoint".getBytes(StandardCharsets.UTF_8));
        ContractExecutionResult exec = new ContractExecutionResult("contract", Sha256Hash.ZERO_HASH,
                new Transaction(params), Sha256Hash.ZERO_HASH, java.util.Set.of(), java.util.Set.of(), 0L, null,
                java.util.Set.of(), 5);
        Contractresult prev = new Contractresult(checkpoint, true, false, Sha256Hash.ZERO_HASH, null,
                exec.toByteArray(), "contract", 5, 5, 0);
        when(store.getContractresult(any(Sha256Hash.class))).thenThrow(
                new net.bigtai.exception.VerificationException.MissingDependencyException(
                        "a configured P2PKH destination must not require history"));

        String p2pkh = new net.bigtai.core.ECKey().toAddress(params).toBase58();
        TreeMap<String, TreeMap<String, BigInteger>> payouts = new TreeMap<>();
        TreeMap<String, BigInteger> byToken = new TreeMap<>();
        byToken.put("aa", BigInteger.TEN);
        payouts.put(p2pkh, byToken);
        Transaction tx = executor.createPayoutTransaction(params, beacon, payouts, new TreeMap<>(), true, store,
                prev, "contract", PredictionState.fresh());
        assertEquals(1, tx.getOutputs().size(),
                "the self-describing Base58 destination is paid without a history scan");
    }

    @Test
    void prunedSpentOutputDefersPayoutRecoveryInsteadOfBurning() throws Exception {
        PQKey resolver = PQKey.createNew();
        Sha256Hash fundingTx = Sha256Hash.of("resolver-funding".getBytes(StandardCharsets.UTF_8));
        Script fundingScript = ScriptBuilder.createOutputScript(resolver);
        String beneficiary = resolver.toAddressString(params);
        ContractEventInfo info = new ContractEventInfo("contract", BigInteger.TEN, "aa", beneficiary, null, null,
                "{\"action\":\"resolve\"}");
        Block event = block(eventTransaction(resolver, fundingTx, fundingScript, true, info));
        Sha256Hash eventHash = event.getHash();

        Sha256Hash resultKey = Sha256Hash.of("payout-checkpoint-event".getBytes(StandardCharsets.UTF_8));
        ContractExecutionResult exec = new ContractExecutionResult("contract", Sha256Hash.ZERO_HASH,
                new Transaction(params), Sha256Hash.ZERO_HASH, java.util.Set.of(), java.util.Set.of(), 0L, null,
                java.util.Set.of(eventHash), 5);
        Contractresult prev = new Contractresult(resultKey, true, false, Sha256Hash.ZERO_HASH, null,
                exec.toByteArray(), "contract", 5, 5, 0);

        ContractBlockStore store = mock(ContractBlockStore.class);
        when(store.getContractresult(resultKey)).thenReturn(prev);
        when(store.get(eventHash)).thenReturn(event);
        // getTransactionOutput returns null: the event's spent funding output
        // has been pruned. An archival node would still verify it.
        assertThrows(net.bigtai.exception.VerificationException.MissingDependencyException.class,
                () -> executor.recoverPayoutScript(store, prev, beneficiary, params),
                "a pruned signing output is unavailable evidence, not an invalid signature");
    }

    @Test
    void aCompletedPayoutScanIsAuthorityOnlyForItsStartingCheckpoint() throws Exception {
        ContractBlockStore store = mock(ContractBlockStore.class);
        Sha256Hash startA = Sha256Hash.of("scan-start-a".getBytes(StandardCharsets.UTF_8));
        Sha256Hash startB = Sha256Hash.of("scan-start-b".getBytes(StandardCharsets.UTF_8));
        Contractresult prevA = new Contractresult(startA, true, false, Sha256Hash.ZERO_HASH, null, null,
                "contract", 5, 5, 0);
        Contractresult prevB = new Contractresult(startB, true, false, Sha256Hash.ZERO_HASH, null, null,
                "contract", 5, 5, 0);
        when(store.getPosState(eq("payoutscan"), any())).thenAnswer(invocation -> {
            String key = invocation.getArgument(1);
            return key.contains(startA.toString()) ? Sha256Hash.ZERO_HASH.getBytes() : null;
        });
        assertNull(executor.recoverPayoutScript(store, prevA, "resolver", params),
                "the completion marker for start A is authoritative");
        // A different starting checkpoint must not reuse that negative result.
        assertThrows(net.bigtai.exception.VerificationException.MissingDependencyException.class,
                () -> executor.recoverPayoutScript(store, prevB, "resolver", params));
        verify(store).getContractresult(startB);
    }

    @Test
    void committeePayoutRecoveryUsesTheEventIndexNotCheckpointHistory() throws Exception {
        PQKey resolver = PQKey.createNew();
        Sha256Hash fundingTx = Sha256Hash.of("committee-index-funding".getBytes(StandardCharsets.UTF_8));
        Script fundingScript = ScriptBuilder.createOutputScript(resolver);
        String beneficiary = resolver.toAddressString(params);
        ContractEventInfo info = new ContractEventInfo("contract", BigInteger.TEN, "aa", beneficiary, null, null,
                "{\"action\":\"resolve\"}");
        Block event = block(eventTransaction(resolver, fundingTx, fundingScript, true, info));
        Sha256Hash eventHash = event.getHash();

        ContractEventRecord record = new ContractEventRecord(eventHash, Sha256Hash.ZERO_HASH, "contract", false,
                false, null, BigInteger.TEN, "aa", beneficiary);
        ContractBlockStore store = mock(ContractBlockStore.class);
        Sha256Hash checkpoint = Sha256Hash.of("committee-index-checkpoint".getBytes(StandardCharsets.UTF_8));
        // A non-zero predecessor makes the old path walk checkpoints. The
        // event index must answer directly instead.
        Contractresult prev = new Contractresult(checkpoint, true, false, Sha256Hash.ZERO_HASH, null, null,
                "contract", 5, 5, 0);
        when(store.getContractEventsByToken("contract")).thenReturn(List.of(record));
        when(store.getBlockEvaluationsByhashs(eventHash))
                .thenReturn(BlockEvaluation.build(eventHash, 0, 5, 0, 0, 2, true));
        when(store.get(eventHash)).thenReturn(event);
        when(store.getTransactionOutput(any(), eq(fundingTx), anyLong()))
                .thenReturn(prevOut("addr", fundingScript, fundingTx));

        assertArrayEquals(fundingScript.getProgram(),
                executor.recoverPayoutScript(store, prev, beneficiary, params),
                "the verified event-index destination is recovered without a checkpoint walk");
        verify(store, never()).getContractresult(any());
    }

    @Test
    void anIndexNegativeLookupFallsBackToCanonicalCheckpoints() throws Exception {
        ContractBlockStore store = mock(ContractBlockStore.class);
        Sha256Hash checkpoint = Sha256Hash.of("committee-absent-checkpoint".getBytes(StandardCharsets.UTF_8));
        Contractresult prev = new Contractresult(checkpoint, true, false, Sha256Hash.ZERO_HASH, null, null,
                "contract", 5, 5, 0);
        ContractEventRecord other = new ContractEventRecord(
                Sha256Hash.of("other-event".getBytes(StandardCharsets.UTF_8)), Sha256Hash.ZERO_HASH, "contract",
                false, false, null, BigInteger.TEN, "aa", "someone-else");
        when(store.getContractEventsByToken("contract")).thenReturn(List.of(other));
        when(store.getBlockEvaluationsByhashs(other.getBlockHash()))
                .thenReturn(BlockEvaluation.build(other.getBlockHash(), 0, 5, 0, 0, 2, true));

        // An unrelated confirmed event in the index is not proof that the
        // resolver's event is absent; the canonical checkpoint must be read and
        // a missing one must defer rather than return "no destination".
        assertThrows(net.bigtai.exception.VerificationException.MissingDependencyException.class,
                () -> executor.recoverPayoutScript(store, prev, "never-active-resolver", params));
        verify(store).getContractresult(checkpoint);
    }

    @Test
    void aCompletedPayoutScanIsAuthoritative() throws Exception {
        ContractBlockStore store = mock(ContractBlockStore.class);
        Sha256Hash checkpoint = Sha256Hash.of("completed-scan-checkpoint".getBytes(StandardCharsets.UTF_8));
        Contractresult prev = new Contractresult(checkpoint, true, false, Sha256Hash.ZERO_HASH, null, null,
                "contract", 5, 5, 0);
        when(store.getPosState(eq("payoutscan"), any()))
                .thenReturn(Sha256Hash.ZERO_HASH.getBytes());

        assertNull(executor.recoverPayoutScript(store, prev, "never-active-resolver", params),
                "a persisted completed scan is the only authoritative negative result");
        verify(store, never()).getContractresult(any());
    }

    @Test
    void aCreateWithResolverIdentityAndPayoutDestinationIsAdmitted() throws Exception {
        PQKey owner = PQKey.createNew();
        PQKey r1 = PQKey.createNew();
        PQKey r2 = PQKey.createNew();
        PQKey r3 = PQKey.createNew();
        Script ownerScript = ScriptBuilder.createOutputScript(owner);
        Sha256Hash prevTx = Sha256Hash.of("resolver-identity".getBytes(StandardCharsets.UTF_8));
        String committee = r1.toAddressString(params) + "," + r2.toAddressString(params) + ","
                + r3.toAddressString(params);
        String payouts = base58Address() + "," + base58Address() + "," + base58Address();

        ContractEventInfo info = new ContractEventInfo("contract", BigInteger.TEN, "aa",
                owner.toAddressString(params), null, null, "{\"action\":\"create\"}");
        Block create = block(eventTransaction(owner, prevTx, ownerScript, true, info));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID("contract")).thenReturn(List.of(predictionMarketToken(committee, payouts)));
        when(store.getTokenID("yes-token")).thenReturn(List.of(outcomeToken("yes-token")));
        when(store.getTokenID("no-token")).thenReturn(List.of(outcomeToken("no-token")));
        when(store.getUserDataListWithBlocktypePubKeyList(anyInt(), anyList())).thenReturn(List.of());
        when(store.getTransactionOutput(any(), eq(prevTx), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, prevTx));
        ServiceBase base = mock(ServiceBase.class);
        when(base.getNetworkParameters()).thenReturn(params);

        assertTrue(new PredictionContractEventHandler().checkPreConfirm(SolidityContext.builder()
                .block(create).store(store).base(base).chainlength(10).build()),
                "PQ resolver identities with configured payout destinations are admitted");
    }

    @Test
    void aCreateWithANonPayableCommitteeMemberIsRejected() throws Exception {
        PQKey owner = PQKey.createNew();
        Script ownerScript = ScriptBuilder.createOutputScript(owner);
        Sha256Hash prevTx = Sha256Hash.of("pq-committee".getBytes(StandardCharsets.UTF_8));
        String pq = owner.toAddressString(params);

        ContractEventInfo info = new ContractEventInfo("contract", BigInteger.TEN, "aa", pq, null, null,
                "{\"action\":\"create\"}");
        Block create = block(eventTransaction(owner, prevTx, ownerScript, true, info));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID("contract")).thenReturn(List.of(predictionMarketToken(pq + "," + pq + "," + pq)));
        when(store.getTokenID("yes-token")).thenReturn(List.of(outcomeToken("yes-token")));
        when(store.getTokenID("no-token")).thenReturn(List.of(outcomeToken("no-token")));
        when(store.getUserDataListWithBlocktypePubKeyList(anyInt(), anyList())).thenReturn(List.of());
        when(store.getTransactionOutput(any(), eq(prevTx), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, prevTx));
        ServiceBase base = mock(ServiceBase.class);
        when(base.getNetworkParameters()).thenReturn(params);

        assertFalse(new PredictionContractEventHandler().checkPreConfirm(SolidityContext.builder()
                .block(create).store(store).base(base).chainlength(10).build()),
                "a PQ committee member without a recorded payout script must not be accepted");
    }

    @Test
    void aCancelledFundedEventIsRefundedInsteadOfLosingItsCollateral() throws Exception {
        PQKey owner = PQKey.createNew();
        Script ownerScript = ScriptBuilder.createOutputScript(owner);
        Sha256Hash prevTx = Sha256Hash.of("cancelled-split".getBytes(StandardCharsets.UTF_8));
        BigInteger collateral = new BigInteger("10");

        ContractEventInfo info = new ContractEventInfo();
        info.setContractTokenid("contract");
        info.setBeneficiaryAddress(owner.toAddressString(params));
        info.setOfferTokenid("aa");
        info.setOfferValue(collateral);
        info.setOfferSystem("{\"action\":\"split\"}");
        Block target = block(eventTransaction(owner, prevTx, ownerScript, true, info));
        Block cancel = block(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
                cancelTransaction(owner, target.getHash()));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutput(any(), eq(prevTx), anyLong()))
                .thenReturn(prevOut("addr", ownerScript, prevTx));
        ContractConnectSupport support = mock(ContractConnectSupport.class);
        when(support.getBlock(target.getHash(), store)).thenReturn(target);
        when(support.getBlock(cancel.getHash(), store)).thenReturn(cancel);

        PredictionConfig splitCfg = new PredictionConfig("contract", new BigInteger("1000"), "aa", "bb", "cc",
                "q?", 0, 100, 500, BigInteger.TEN, List.of("r1", "r2", "r3"), 2);

        // Activated: the cancellation keeps the event in the set as an internal
        // refund so confirmation spending its input does not destroy value.
        java.util.List<Event> events = executor.collect(support, store,
                java.util.Set.of(target.getHash(), cancel.getHash()), splitCfg, params, true);
        assertEquals(1, events.size());
        Event cancelled = events.get(0);
        assertTrue(cancelled.authenticated);
        assertArrayEquals(ownerScript.getProgram(), cancelled.payoutScript);
        assertEquals(collateral, cancelled.burnCollateral);

        TreeMap<String, TreeMap<String, BigInteger>> payouts = new TreeMap<>();
        assertFalse(executor.applyEvent(PredictionState.fresh(), splitCfg, cancelled, payouts, 1, true));
        assertEquals(collateral, payouts.get(owner.toAddressString(params)).get("aa"),
                "the cancelled split returns the collateral confirmation would spend");

        // Below the activation boundary the historical drop is preserved.
        assertTrue(executor.collect(support, store, java.util.Set.of(target.getHash(), cancel.getHash()),
                splitCfg, params, false).isEmpty());
    }

    @Test
    void nonPayToPublicKeyHashSpendIsNotAuthenticated() throws Exception {
        PQKey signer = PQKey.createNew();
        Sha256Hash prevTx = Sha256Hash.of("bare-prev".getBytes(StandardCharsets.UTF_8));
        // A bare <pubkey> OP_CHECKSIG output is not the supported P2PKH form, so
        // there is no rule that proves this key authorized the spend.
        Script bare = new ScriptBuilder().data(signer.getPubKey()).op(0xac).build(); // OP_CHECKSIG
        Transaction tx = new Transaction(params);
        tx.addInput(Sha256Hash.ZERO_HASH, prevTx, 0, new Script(new byte[] {}));
        tx.getInputs().get(0).setScriptSig(new ScriptBuilder()
                .data(new byte[] { 1, 2, 3, 4 }).data(signer.getPubKey()).build());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutput(any(), eq(prevTx), anyLong())).thenReturn(prevOut("addr", bare, prevTx));

        Block eventBlock = block(tx);
        Event e = new Event();
        e.beneficiary = signer.toAddressString(params);
        executor.authenticate(e, eventBlock, store, params);
        assertFalse(e.authenticated);
        assertNull(e.payoutScript);
    }

    private Token predictionMarketToken() {
        PQKey r1 = PQKey.createNew();
        PQKey r2 = PQKey.createNew();
        PQKey r3 = PQKey.createNew();
        String committee = r1.toAddressString(params) + "," + r2.toAddressString(params) + ","
                + r3.toAddressString(params);
        String payouts = base58Address() + "," + base58Address() + "," + base58Address();
        return predictionMarketToken(committee, payouts);
    }

    private Token predictionMarketToken(String committee) {
        return predictionMarketToken(committee, null);
    }

    private Token predictionMarketToken(String committee, String committeePayout) {
        Token token = predictionToken();
        TokenKeyValues values = token.getTokenKeyValues();
        put(values, "S", "1000");
        put(values, "collateralTokenid", NetworkParameters.BIGT_AI_TOKENID_STRING);
        put(values, "yesTokenid", "yes-token");
        put(values, "noTokenid", "no-token");
        put(values, "resolutionTimeSec", "1000");
        put(values, "disputeWindowSec", "100");
        put(values, "autoInvalidSec", "500");
        put(values, "committee", committee);
        if (committeePayout != null) {
            put(values, "committeePayout", committeePayout);
        }
        return token;
    }

    private String base58Address() {
        return new net.bigtai.core.ECKey().toAddress(params).toBase58();
    }

    private String base58Committee() {
        return new net.bigtai.core.ECKey().toAddress(params).toBase58() + ","
                + new net.bigtai.core.ECKey().toAddress(params).toBase58() + ","
                + new net.bigtai.core.ECKey().toAddress(params).toBase58();
    }

    private static Token outcomeToken(String tokenid) {
        Token token = new Token(tokenid, tokenid);
        token.setAmount(new BigInteger("1000"));
        token.setTokenstop(true);
        token.setDomainNameBlockHash(Sha256Hash.ZERO_HASH.toString());
        return token;
    }

    private static void put(TokenKeyValues values, String key, String value) {
        KeyValue kv = new KeyValue();
        kv.setKey(key);
        kv.setValue(value);
        values.addKeyvalue(kv);
    }

    private static Token predictionToken() {
        Token token = new Token("contract", "Prediction");
        TokenKeyValues values = new TokenKeyValues();
        KeyValue kv = new KeyValue();
        kv.setKey("classname");
        kv.setValue(PredictionContractExecutor.CLASSNAME);
        values.addKeyvalue(kv);
        token.setTokenKeyValues(values);
        return token;
    }

    private static Token stablecoinToken(String tokenid) {
        Token token = new Token(tokenid, "USDX");
        token.setConfirmed(true);
        TokenKeyValues values = new TokenKeyValues();
        KeyValue kv = new KeyValue();
        kv.setKey(StablecoinPolicySupport.ASSET_CLASS_KEY);
        kv.setValue(StablecoinPolicySupport.ASSET_CLASS_STABLECOIN);
        values.addKeyvalue(kv);
        token.setTokenKeyValues(values);
        return token;
    }
}
