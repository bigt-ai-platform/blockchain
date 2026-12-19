package net.bigtai.l1.contract.confirmation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.ContractEventInfo;
import net.bigtai.core.ContractExecutionResult;
import net.bigtai.core.EVMTransactionInfo;
import net.bigtai.core.KeyValue;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.TokenKeyValues;
import net.bigtai.core.TokenType;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.l1.contract.data.Contractresult;
import net.bigtai.l1.contract.executor.ContractExecutor;
import net.bigtai.l1.contract.executor.ContractExecutorRegistry;
import net.bigtai.l1.contract.store.ContractBlockStore;
import net.bigtai.layer1.params.OrderMatchL1TestParams;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.base.ServiceBaseConnect;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.server.service.base.handler.ContractConnectSupport;
import net.bigtai.store.BlockStoreInterface;

/**
 * H1 (2026-12-23 review): a referenced contract event must be accepted or
 * vetoed from the confirming beacon's branch verdict, not from a node-local
 * {@code solid < 0} parking flag. Two stores holding the same event with
 * different local solid values must make the same decision.
 */
class BranchVerdictContractConfirmationTest {

    private final NetworkParameters params = new OrderMatchL1TestParams();
    private static final String CONTRACT_ID = "contract-1";
    private static final String EVM_CLASSNAME = "test.evm.Contract";

    @AfterEach
    void clearExecutorRegistry() {
        ContractExecutorRegistry.clear();
    }

    @Test
    void acceptedEventConfirmsIdenticallyWhenOnlyLocalSolidDiffers() throws Exception {
        Block event = eventBlock();
        Sha256Hash eventHash = event.getHash();
        Sha256Hash rewardParent = Sha256Hash.of("reward-parent".getBytes(StandardCharsets.UTF_8));

        ContractBlockStore parked = storeWithSolid(eventHash, -1L);
        ContractBlockStore solid = storeWithSolid(eventHash, 2L);
        ReferenceVerdicts.Result parkedVerdict = branchVerdict(parked, eventHash, rewardParent, true);
        ReferenceVerdicts.Result solidVerdict = branchVerdict(solid, eventHash, rewardParent, true);
        assertEquals(true, parkedVerdict.isAccepted(eventHash));
        assertEquals(true, solidVerdict.isAccepted(eventHash));

        ServiceBaseConfirmation parkedBase = mock(ServiceBaseConfirmation.class);
        ServiceBaseConfirmation solidBase = mock(ServiceBaseConfirmation.class);
        L1ContractExecutionConfirmation confirmation = new L1ContractExecutionConfirmation();
        confirmation.confirmContractEventTransaction(parkedBase, event, true, 10L, parked, eventHash,
                parkedVerdict);
        confirmation.confirmContractEventTransaction(solidBase, event, true, 10L, solid, eventHash,
                solidVerdict);

        verify(parked).updateBlockEvaluationConfirmed(eventHash, true);
        verify(solid).updateBlockEvaluationConfirmed(eventHash, true);
        verify(parkedBase).confirmTransaction(eq(event), eq(true),
                org.mockito.ArgumentMatchers.<BlockStoreInterface>eq(parked), eq(eventHash));
        verify(solidBase).confirmTransaction(eq(event), eq(true),
                org.mockito.ArgumentMatchers.<BlockStoreInterface>eq(solid), eq(eventHash));
    }

    @Test
    void branchVetoedEventIsSkippedIdenticallyWhenOnlyLocalSolidDiffers() throws Exception {
        Block event = eventBlock();
        Sha256Hash eventHash = event.getHash();
        Sha256Hash rewardParent = Sha256Hash.of("reward-parent-veto".getBytes(StandardCharsets.UTF_8));

        ContractBlockStore parked = storeWithSolid(eventHash, -1L);
        ContractBlockStore solid = storeWithSolid(eventHash, 2L);
        ReferenceVerdicts.Result parkedVerdict = branchVerdict(parked, eventHash, rewardParent, false);
        ReferenceVerdicts.Result solidVerdict = branchVerdict(solid, eventHash, rewardParent, false);
        assertEquals(true, parkedVerdict.isVetoed(eventHash));
        assertEquals(true, solidVerdict.isVetoed(eventHash));

        ServiceBaseConfirmation parkedBase = mock(ServiceBaseConfirmation.class);
        ServiceBaseConfirmation solidBase = mock(ServiceBaseConfirmation.class);
        L1ContractExecutionConfirmation confirmation = new L1ContractExecutionConfirmation();
        confirmation.confirmContractEventTransaction(parkedBase, event, true, 10L, parked, eventHash,
                parkedVerdict);
        confirmation.confirmContractEventTransaction(solidBase, event, true, 10L, solid, eventHash,
                solidVerdict);

        verify(parked, never()).updateBlockEvaluationConfirmed(any(), anyBoolean());
        verify(solid, never()).updateBlockEvaluationConfirmed(any(), anyBoolean());
        verify(parkedBase, never()).confirmTransaction(any(Block.class), anyBoolean(),
                any(BlockStoreInterface.class), any(Sha256Hash.class));
        verify(solidBase, never()).confirmTransaction(any(Block.class), anyBoolean(),
                any(BlockStoreInterface.class), any(Sha256Hash.class));
    }

    @Test
    void genericContractConfirmationUsesBeaconAcceptedSetNotLocalSolid() throws Exception {
        Block event = eventBlock();
        Sha256Hash eventHash = event.getHash();
        Sha256Hash rewardParent = Sha256Hash.of("reward-parent-generic".getBytes(StandardCharsets.UTF_8));
        List<Set<Sha256Hash>> observedRefs = new ArrayList<>();
        registerExecutor(observedRefs);

        ContractBlockStore parked = storeForGenericContract(eventHash, -1L);
        ContractBlockStore solid = storeForGenericContract(eventHash, 2L);
        BlockWrap beacon = beaconWithContractResult(Set.of(eventHash), rewardParent);

        ReferenceVerdicts.Result parkedVerdict = branchVerdict(parked, eventHash, rewardParent, true);
        ReferenceVerdicts.Result solidVerdict = branchVerdict(solid, eventHash, rewardParent, true);
        ServiceBaseConfirmation parkedBase = baseForGenericContract(parked, event, beacon, Set.of(eventHash));
        ServiceBaseConfirmation solidBase = baseForGenericContract(solid, event, beacon, Set.of(eventHash));

        L1ContractExecutionConfirmation confirmation = new L1ContractExecutionConfirmation();
        confirmation.confirmContractExecution(parkedBase, beacon, true, parked, parkedVerdict);
        confirmation.confirmContractExecution(solidBase, beacon, true, solid, solidVerdict);

        assertEquals(2, observedRefs.size());
        assertEquals(Set.of(eventHash), observedRefs.get(0));
        assertEquals(Set.of(eventHash), observedRefs.get(1));
        verify(parked).updateBlockEvaluationConfirmed(eventHash, true);
        verify(solid).updateBlockEvaluationConfirmed(eventHash, true);
    }

    @Test
    void genericContractConfirmationSkipsBranchVetoedEventRegardlessOfLocalSolid() throws Exception {
        Block event = eventBlock();
        Sha256Hash eventHash = event.getHash();
        Sha256Hash rewardParent = Sha256Hash.of("reward-parent-generic-veto".getBytes(StandardCharsets.UTF_8));
        List<Set<Sha256Hash>> observedRefs = new ArrayList<>();
        registerExecutor(observedRefs);

        ContractBlockStore parked = storeForGenericContract(eventHash, -1L);
        ContractBlockStore solid = storeForGenericContract(eventHash, 2L);
        BlockWrap beacon = beaconWithContractResult(Set.of(eventHash), rewardParent);

        ReferenceVerdicts.Result parkedVerdict = branchVerdict(parked, eventHash, rewardParent, false);
        ReferenceVerdicts.Result solidVerdict = branchVerdict(solid, eventHash, rewardParent, false);
        // The recorded set deliberately names the hash; the branch verdict is
        // what vetoes it, so neither store may execute it regardless of solid.
        ServiceBaseConfirmation parkedBase = baseForGenericContract(parked, event, beacon, Set.of(eventHash));
        ServiceBaseConfirmation solidBase = baseForGenericContract(solid, event, beacon, Set.of(eventHash));

        L1ContractExecutionConfirmation confirmation = new L1ContractExecutionConfirmation();
        confirmation.confirmContractExecution(parkedBase, beacon, true, parked, parkedVerdict);
        confirmation.confirmContractExecution(solidBase, beacon, true, solid, solidVerdict);

        assertEquals(2, observedRefs.size());
        assertEquals(Set.of(), observedRefs.get(0));
        assertEquals(Set.of(), observedRefs.get(1));
        verify(parked, never()).updateBlockEvaluationConfirmed(any(), anyBoolean());
        verify(solid, never()).updateBlockEvaluationConfirmed(any(), anyBoolean());
    }

    @Test
    void evmConfirmationUsesBeaconAcceptedSetNotLocalSolid() throws Exception {
        Block evm = evmBlock();
        Sha256Hash evmHash = evm.getHash();
        Sha256Hash rewardParent = Sha256Hash.of("reward-parent-evm".getBytes(StandardCharsets.UTF_8));
        List<Set<Sha256Hash>> observedRefs = new ArrayList<>();
        registerExecutor(observedRefs);

        ContractBlockStore parked = storeForEvm(evmHash, -1L);
        ContractBlockStore solid = storeForEvm(evmHash, 2L);
        BlockWrap beacon = beacon(Set.of(evmHash), rewardParent, false);

        ReferenceVerdicts.Result parkedVerdict = branchVerdict(parked, evmHash, rewardParent, true);
        ReferenceVerdicts.Result solidVerdict = branchVerdict(solid, evmHash, rewardParent, true);
        ServiceBaseConfirmation parkedBase = baseForEvm(parked, evm, beacon, Set.of(evmHash));
        ServiceBaseConfirmation solidBase = baseForEvm(solid, evm, beacon, Set.of(evmHash));

        L1ContractExecutionConfirmation confirmation = new L1ContractExecutionConfirmation();
        confirmation.confirmContractExecution(parkedBase, beacon, true, parked, parkedVerdict);
        confirmation.confirmContractExecution(solidBase, beacon, true, solid, solidVerdict);

        assertEquals(2, observedRefs.size());
        assertEquals(Set.of(evmHash), observedRefs.get(0));
        assertEquals(Set.of(evmHash), observedRefs.get(1));
        verify(parked).updateBlockEvaluationConfirmed(evmHash, true);
        verify(solid).updateBlockEvaluationConfirmed(evmHash, true);
    }

    @Test
    void genericContractConfirmationPropagatesStoreFailure() throws Exception {
        Block event = eventBlock();
        Sha256Hash rewardParent = Sha256Hash.of("reward-parent-fail".getBytes(StandardCharsets.UTF_8));
        ContractBlockStore store = mock(ContractBlockStore.class);
        BlockWrap beacon = beaconWithContractResult(Set.of(event.getHash()), rewardParent);
        ServiceBaseConfirmation base = mock(ServiceBaseConfirmation.class);
        when(base.getNetworkParameters()).thenReturn(params);
        when(base.newServiceBaseConnect()).thenReturn(mock(ServiceBaseConnect.class));
        when(base.settlementReferences(eq(beacon.getBlockHash()), eq(store)))
                .thenThrow(new BlockStoreException("store read failed"));

        assertThrows(RuntimeException.class,
                () -> new L1ContractExecutionConfirmation()
                        .confirmContractExecution(base, beacon, true, store));
    }

    @Test
    void evmConfirmationPropagatesStoreFailure() throws Exception {
        Block evm = evmBlock();
        Sha256Hash rewardParent = Sha256Hash.of("reward-parent-evm-fail".getBytes(StandardCharsets.UTF_8));
        ContractBlockStore store = mock(ContractBlockStore.class);
        BlockWrap beacon = beacon(Set.of(evm.getHash()), rewardParent, false);
        ServiceBaseConfirmation base = mock(ServiceBaseConfirmation.class);
        when(base.getNetworkParameters()).thenReturn(params);
        when(base.newServiceBaseConnect()).thenReturn(mock(ServiceBaseConnect.class));
        when(base.settlementReferences(eq(beacon.getBlockHash()), eq(store)))
                .thenThrow(new BlockStoreException("store read failed"));

        assertThrows(RuntimeException.class,
                () -> new L1ContractExecutionConfirmation()
                        .confirmContractExecution(base, beacon, true, store));
    }

    private Block eventBlock() {
        ContractEventInfo info = new ContractEventInfo("contract", java.math.BigInteger.ONE, "offer", "addr",
                null, null, "system");
        Transaction tx = new Transaction(params);
        tx.setDataClassName("ContractEvent");
        tx.setData(info.toByteArray());
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CONTRACT_EVENT.name(), 0, 0);
        block.addTransaction(tx);
        return block;
    }

    private Block evmBlock() {
        EVMTransactionInfo info = new EVMTransactionInfo(CONTRACT_ID, "from", "0x01", BigInteger.ONE,
                new byte[] { 1 }, 1000L, BigInteger.ONE, 0L, CONTRACT_ID, false);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("EVMTransactionInfo");
        tx.setData(info.toByteArray());
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_EVM_CALL.name(), 0, 0);
        block.addTransaction(tx);
        return block;
    }

    private BlockWrap beaconWithContractResult(Set<Sha256Hash> refs, Sha256Hash rewardParent) {
        BlockWrap wrap = beacon(refs, rewardParent, true);
        return wrap;
    }

    private BlockWrap beacon(Set<Sha256Hash> refs, Sha256Hash rewardParent, boolean hasContractResult) {
        RewardInfo info = new RewardInfo(rewardParent, refs, 10);
        if (hasContractResult) {
            info.setContractResult(Sha256Hash.of("contract-result".getBytes(StandardCharsets.UTF_8)));
        }
        Transaction tx = new Transaction(params);
        tx.setData(info.toByteArray());
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        block.addTransaction(tx);
        return new BlockWrap(block, BlockEvaluation.build(block.getHash(), 0, 10, 0, 0, 2, true), params);
    }

    private void registerExecutor(List<Set<Sha256Hash>> observedRefs) {
        ContractExecutor executor = new ContractExecutor() {
            @Override
            public ContractExecutionResult executeContract(ContractConnectSupport support,
                    NetworkParameters networkParameters, Block block, BlockStoreInterface blockStore,
                    String contractid, Contractresult prevHash, Set<Sha256Hash> referencedblocks) {
                observedRefs.add(Set.copyOf(referencedblocks));
                if (referencedblocks.isEmpty()) {
                    return null;
                }
                Transaction outputTx = mock(Transaction.class);
                when(outputTx.getOutputs()).thenReturn(List.of(mock(TransactionOutput.class)));
                return new ContractExecutionResult(contractid,
                        Sha256Hash.of("output-tx".getBytes(StandardCharsets.UTF_8)), outputTx,
                        Sha256Hash.ZERO_HASH, Set.of(), Set.of(), 0L, Set.of(),
                        Set.copyOf(referencedblocks), 1L);
            }
        };
        ContractExecutorRegistry.register(executor);
        ContractExecutorRegistry.register(EVM_CLASSNAME, executor);
    }

    private ContractBlockStore storeForGenericContract(Sha256Hash eventHash, long solid) throws Exception {
        ContractBlockStore store = storeWithSolid(eventHash, solid);
        when(store.getBlockType(eventHash)).thenReturn(BlockType.BLOCKTYPE_CONTRACT_EVENT);
        when(store.getTokenTypeList(TokenType.contract.ordinal()))
                .thenReturn(List.of(contractToken()));
        when(store.getMaxConfirmedContractresult(CONTRACT_ID)).thenReturn(Contractresult.firstContractresult());
        return store;
    }

    private ServiceBaseConfirmation baseForGenericContract(ContractBlockStore store, Block event,
            BlockWrap beacon, Set<Sha256Hash> references) throws Exception {
        ServiceBaseConfirmation base = mock(ServiceBaseConfirmation.class);
        when(base.getNetworkParameters()).thenReturn(params);
        when(base.newServiceBaseConnect()).thenReturn(mock(ServiceBaseConnect.class));
        when(base.getBlock(event.getHash(), store)).thenReturn(event);
        when(base.settlementReferences(beacon.getBlockHash(), store)).thenReturn(references);
        return base;
    }

    private ContractBlockStore storeForEvm(Sha256Hash evmHash, long solid) throws Exception {
        ContractBlockStore store = storeWithSolid(evmHash, solid);
        when(store.getBlockType(evmHash)).thenReturn(BlockType.BLOCKTYPE_EVM_CALL);
        when(store.getTokenID(CONTRACT_ID)).thenReturn(List.of(evmToken()));
        when(store.getMaxConfirmedContractresult(CONTRACT_ID)).thenReturn(Contractresult.firstContractresult());
        return store;
    }

    private ServiceBaseConfirmation baseForEvm(ContractBlockStore store, Block evm, BlockWrap beacon,
            Set<Sha256Hash> references) throws Exception {
        ServiceBaseConfirmation base = mock(ServiceBaseConfirmation.class);
        when(base.getNetworkParameters()).thenReturn(params);
        when(base.newServiceBaseConnect()).thenReturn(mock(ServiceBaseConnect.class));
        when(base.getBlock(evm.getHash(), store)).thenReturn(evm);
        when(base.settlementReferences(beacon.getBlockHash(), store)).thenReturn(references);
        return base;
    }

    private Token contractToken() {
        Token token = new Token(CONTRACT_ID, "Contract");
        TokenKeyValues values = new TokenKeyValues();
        KeyValue kv = new KeyValue();
        kv.setKey("classname");
        kv.setValue("test.generic.Contract");
        values.addKeyvalue(kv);
        token.setTokenKeyValues(values);
        return token;
    }

    private Token evmToken() {
        Token token = new Token(CONTRACT_ID, "EVM");
        TokenKeyValues values = new TokenKeyValues();
        KeyValue kv = new KeyValue();
        kv.setKey("classname");
        kv.setValue(EVM_CLASSNAME);
        values.addKeyvalue(kv);
        token.setTokenKeyValues(values);
        return token;
    }

    private ContractBlockStore storeWithSolid(Sha256Hash eventHash, long solid) throws Exception {
        ContractBlockStore store = mock(ContractBlockStore.class);
        when(store.getBlockEvaluationsByhashs(eventHash))
                .thenReturn(BlockEvaluation.build(eventHash, 0, 10, 0, 0, solid, false));
        return store;
    }

    private ReferenceVerdicts.Result branchVerdict(BlockStoreInterface store, Sha256Hash eventHash,
            Sha256Hash rewardParent, boolean accepted) throws Exception {
        String entry = (accepted ? "A|" : "L|") + eventHash + "\n";
        String summaryKey = "sum|" + Utils.HEX.encode(rewardParent.getBytes());
        when(store.getPosState(eq(ReferenceVerdicts.OUTCOME_SERVICE), eq(summaryKey)))
                .thenReturn(ReferenceVerdicts.frameSummary("B|1\n" + entry));
        return ReferenceVerdicts.evaluate(10L, List.of(eventHash), store, null, rewardParent, rewardParent);
    }
}
