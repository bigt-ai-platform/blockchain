package net.bigtai.l1.contract.store;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.bigtai.core.ContractEventCancel;
import net.bigtai.core.ContractEventRecord;
import net.bigtai.core.ContractExecutionResult;
import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.l1.contract.data.Contractresult;
import net.bigtai.store.BlockStoreInterface;

/**
 * L1 contract/EVM storage capability. The contract tables are provisioned only
 * by the order/contract store subclasses; the shared core store must not
 * contain these methods.
 */
public interface ContractBlockStore extends BlockStoreInterface {

    void insertContractEvent(Collection<ContractEventRecord> records) throws BlockStoreException;

    ContractEventRecord getContractEvent(Sha256Hash blockhash, Sha256Hash collectionhash)
            throws BlockStoreException;

    List<ContractEventRecord> getContractEvents(Sha256Hash blockhash) throws BlockStoreException;

    /**
     * Every event row for one contract token, in deterministic block-hash
     * order. Uses the contractevent index directly instead of walking the
     * contract's checkpoint chain, so resolving a payout destination is bounded
     * by the number of events, not by the number of checkpoints.
     */
    List<ContractEventRecord> getContractEventsByToken(String contracttokenid) throws BlockStoreException;

    void updateContractEventSpent(Collection<ContractEventRecord> records) throws BlockStoreException;

    void updateContractEventBlockhash(Sha256Hash blockhash, Sha256Hash collectinghash, boolean confirm,
            boolean spent, Sha256Hash spenderBlockHash) throws BlockStoreException;

    void updateContractEventPrevhash(Sha256Hash collectinghash, boolean confirm, boolean spent,
            Sha256Hash spenderBlockHash) throws BlockStoreException;

    Map<Sha256Hash, ContractEventRecord> getContractEventPrev(String contractid, Sha256Hash prevHash)
            throws BlockStoreException;

    void insertContractResult(ContractExecutionResult record, Sha256Hash blockhash) throws BlockStoreException;

    void insertEVMReceipt(Sha256Hash blockhash, String contracttokenid, byte[] receipt)
            throws BlockStoreException;

    byte[] getEVMReceipt(Sha256Hash blockhash) throws BlockStoreException;

    List<byte[]> getEVMReceiptsByToken(String contracttokenid) throws BlockStoreException;

    void updateContractResultSpent(Sha256Hash contractResult, Sha256Hash spentBlock, boolean spent)
            throws BlockStoreException;

    void updateContractResultConfirmed(Sha256Hash record, boolean confirm) throws BlockStoreException;

    Contractresult getContractresult(Sha256Hash blockhash) throws BlockStoreException;

    List<Contractresult> getContractresultWithPrev(Sha256Hash prev) throws BlockStoreException;

    void insertContractEventCancel(ContractEventCancel contractEventCancel) throws BlockStoreException;

    /** Cancel blocks that target {@code eventBlockHash}, newest/any order. */
    List<Sha256Hash> getContractEventCancelBlockHashes(Sha256Hash eventBlockHash) throws BlockStoreException;

    void updateContractEventCancelSpent(Set<Sha256Hash> cancels, Sha256Hash blockhash, Boolean spent)
            throws BlockStoreException;

    void updateContractresultChainlength(Sha256Hash blockhash, long chainlength) throws BlockStoreException;

    Contractresult getMaxRewardChainlengthContractresult(String contracttokenid) throws BlockStoreException;

    Contractresult getMaxConfirmedContractresult(String contracttokenid) throws BlockStoreException;

    List<Contractresult> getLowerConfirmedContractresult(String contracttokenid, long chainlength)
            throws BlockStoreException;

    List<ContractEventRecord> getContractEventRecordOpen(String tokenid) throws BlockStoreException;

    /** Requires a contract-capable store; throws if this store has no contract schema. */
    static ContractBlockStore of(BlockStoreInterface store) {
        if (store instanceof ContractBlockStore contractStore) {
            return contractStore;
        }
        throw new IllegalStateException(
                "contract actions require a contract-capable store, got " + store.getClass().getName());
    }
}
