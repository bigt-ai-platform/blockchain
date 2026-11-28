package net.bigtai.l1.contract.confirmation;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.ContractEventInfo;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.l1.contract.data.Contractresult;
import net.bigtai.l1.contract.store.ContractBlockStore;
import net.bigtai.layer1.params.OrderMatchL1TestParams;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.base.ServiceBaseConfirmation;

/**
 * Unconfirmation must undo the prediction result row and the predecessor spend
 * it recorded; otherwise the next execution loads a result from the discarded
 * branch as its starting position.
 */
class PredictionRollbackTest {

    private final NetworkParameters params = new OrderMatchL1TestParams();

    private static Sha256Hash resultKey(Sha256Hash beacon, String contractid) {
        return Sha256Hash.of((beacon.toString() + ":" + contractid).getBytes(StandardCharsets.UTF_8));
    }

    private Block eventBlock(String contractid, String marker) {
        ContractEventInfo info = new ContractEventInfo(contractid, BigInteger.ONE, "offer", "addr", null, null,
                "system");
        Transaction tx = new Transaction(params);
        tx.setDataClassName("ContractEvent");
        tx.setData(info.toByteArray());
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CONTRACT_EVENT.name(), 0, 0);
        block.addTransaction(tx);
        if (marker != null) {
            Transaction extra = new Transaction(params);
            extra.setData(marker.getBytes(StandardCharsets.UTF_8));
            block.addTransaction(extra);
        }
        return block;
    }

    private Block cancelBlock(Sha256Hash target) {
        Transaction tx = new Transaction(params);
        tx.setDataClassName("ContractEventCancel");
        tx.setData(new net.bigtai.core.ContractEventCancelInfo(target).toByteArray());
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL.name(), 0, 0);
        block.addTransaction(tx);
        return block;
    }

    private BlockWrap beacon(Set<Sha256Hash> refs) {
        RewardInfo info = new RewardInfo(Sha256Hash.of("prev-reward".getBytes(StandardCharsets.UTF_8)), refs, 10);
        Transaction tx = new Transaction(params);
        tx.setData(info.toByteArray());
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        block.addTransaction(tx);
        return new BlockWrap(block, BlockEvaluation.build(block.getHash(), 0, 10, 0, 0, 2, true), params);
    }

    @Test
    void unconfirmationUnconfirmsTheResultAndRestoresItsPredecessor() throws Exception {
        String contractid = "contract-1";
        Block event = eventBlock(contractid, "e1");
        Sha256Hash eventHash = event.getHash();
        BlockWrap beacon = beacon(Set.of(eventHash));
        Sha256Hash resultKey = resultKey(beacon.getBlockHash(), contractid);
        Sha256Hash prevKey = Sha256Hash.of("previous-result".getBytes(StandardCharsets.UTF_8));

        Contractresult result = new Contractresult(resultKey, true, false, prevKey, null, new byte[0], contractid,
                10, 10, 0L);
        Contractresult predecessor = new Contractresult(prevKey, true, true, null, resultKey, new byte[0], contractid,
                9, 9, 0L);

        ContractBlockStore store = mock(ContractBlockStore.class);
        when(store.getContractresult(resultKey)).thenReturn(result);
        when(store.getContractresult(prevKey)).thenReturn(predecessor);

        ServiceBaseConfirmation base = mock(ServiceBaseConfirmation.class);
        when(base.getBlock(eventHash, store)).thenReturn(event);
        when(base.settlementReferences(beacon.getBlockHash(), store)).thenReturn(Set.of(eventHash));

        new L1ContractExecutionConfirmation().confirmContractExecution(base, beacon, false, store);

        verify(store).updateContractResultConfirmed(resultKey, false);
        verify(store).updateContractresultChainlength(resultKey, -1L);
        verify(store).updateContractResultSpent(eq(prevKey), isNull(), eq(false));
    }

    @Test
    void aMissingEventFailsRollbackWithARetryableDependency() throws Exception {
        String contractid = "contract-missing";
        Block event = eventBlock(contractid, "missing");
        Sha256Hash eventHash = event.getHash();
        BlockWrap beacon = beacon(Set.of(eventHash));
        ContractBlockStore store = mock(ContractBlockStore.class);
        ServiceBaseConfirmation base = mock(ServiceBaseConfirmation.class);
        // The event block cannot be read: rollback must retry, not silently
        // leave an orphaned result confirmed.
        when(base.getBlock(eventHash, store)).thenReturn(null);
        when(base.settlementReferences(beacon.getBlockHash(), store)).thenReturn(Set.of(eventHash));

        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.exception.VerificationException.L1RollbackDependencyException.class,
                () -> new L1ContractExecutionConfirmation().confirmContractExecution(base, beacon, false, store));
    }

    @Test
    void aMissingCancellationTargetFailsRollbackWithARetryableDependency() throws Exception {
        Sha256Hash target = Sha256Hash.of("missing-cancel-target".getBytes(StandardCharsets.UTF_8));
        Block cancel = cancelBlock(target);
        Sha256Hash cancelHash = cancel.getHash();
        BlockWrap beacon = beacon(Set.of(cancelHash));
        ContractBlockStore store = mock(ContractBlockStore.class);
        ServiceBaseConfirmation base = mock(ServiceBaseConfirmation.class);
        when(base.getBlock(cancelHash, store)).thenReturn(cancel);
        // The target carries the contract id. Without it the rollback cannot
        // know which result this beacon wrote, so it must retry.
        when(base.getBlock(target, store)).thenReturn(null);
        when(base.settlementReferences(beacon.getBlockHash(), store)).thenReturn(Set.of(cancelHash));

        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.exception.VerificationException.L1RollbackDependencyException.class,
                () -> new L1ContractExecutionConfirmation().confirmContractExecution(base, beacon, false, store));
    }

    @Test
    void aPredecessorSpentByAnotherResultIsNotRestored() throws Exception {
        String contractid = "contract-2";
        Block event = eventBlock(contractid, "e2");
        Sha256Hash eventHash = event.getHash();
        BlockWrap beacon = beacon(Set.of(eventHash));
        Sha256Hash resultKey = resultKey(beacon.getBlockHash(), contractid);
        Sha256Hash prevKey = Sha256Hash.of("previous-result-2".getBytes(StandardCharsets.UTF_8));

        Contractresult result = new Contractresult(resultKey, true, false, prevKey, null, new byte[0], contractid,
                10, 10, 0L);
        // A later result already spent the predecessor.
        Contractresult predecessor = new Contractresult(prevKey, true, true, null,
                Sha256Hash.of("later-result".getBytes(StandardCharsets.UTF_8)), new byte[0], contractid, 9, 9, 0L);

        ContractBlockStore store = mock(ContractBlockStore.class);
        when(store.getContractresult(resultKey)).thenReturn(result);
        when(store.getContractresult(prevKey)).thenReturn(predecessor);

        ServiceBaseConfirmation base = mock(ServiceBaseConfirmation.class);
        when(base.getBlock(eventHash, store)).thenReturn(event);
        when(base.settlementReferences(beacon.getBlockHash(), store)).thenReturn(Set.of(eventHash));

        new L1ContractExecutionConfirmation().confirmContractExecution(base, beacon, false, store);

        verify(store).updateContractResultConfirmed(resultKey, false);
        verify(store, never()).updateContractResultSpent(any(), any(), eq(false));
    }
}
