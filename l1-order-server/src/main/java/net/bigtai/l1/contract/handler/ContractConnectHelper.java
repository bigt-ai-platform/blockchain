package net.bigtai.l1.contract.handler;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import net.bigtai.l1.contract.store.ContractBlockStore;
import net.bigtai.core.Block;
import net.bigtai.core.ContractEventCancel;
import net.bigtai.core.ContractEventCancelInfo;
import net.bigtai.core.ContractEventInfo;
import net.bigtai.core.ContractEventRecord;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.exception.BlockInvalidException;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.store.BlockStoreInterface;

/** L1 connect logic for contract-event and contract-cancel blocks. */
public final class ContractConnectHelper {

    private ContractConnectHelper() {
    }

    public static void connectContractEventCancel(Block block, BlockStoreInterface store)
            throws BlockStoreException {
        byte[] data = payload(block, "contract-event-cancel", "ContractEventCancelInfo");
        ContractEventCancelInfo info;
        try {
            info = new ContractEventCancelInfo().parseChecked(data);
        } catch (RuntimeException e) {
            throw new BlockInvalidException("malformed contract-event-cancel payload", e);
        }
        if (info.getBlockHash() == null) {
            throw new BlockInvalidException("contract-event-cancel payload has no target");
        }
        ContractEventCancel record = new ContractEventCancel(info.getBlockHash());
        record.setBlockHash(block.getHash());
        ContractBlockStore.of(store).insertContractEventCancel(record);
    }

    public static void connectContractEvent(Block block, BlockStoreInterface store) throws BlockStoreException {
        byte[] data = payload(block, "contract-event", "ContractEventInfo");
        ContractEventInfo reqInfo;
        try {
            reqInfo = new ContractEventInfo().parseChecked(data);
        } catch (IOException | RuntimeException e) {
            throw new BlockInvalidException("malformed contract-event payload", e);
        }
        ContractEventRecord record = new ContractEventRecord(block.getHash(), Sha256Hash.ZERO_HASH,
                reqInfo.getContractTokenid(), false, false, null, reqInfo.getOfferValue(),
                reqInfo.getOfferTokenid(), reqInfo.getBeneficiaryAddress());
        List<ContractEventRecord> events = new ArrayList<>();
        events.add(record);
        ContractBlockStore.of(store).insertContractEvent(events);
    }

    private static byte[] payload(Block block, String kind, String expectedDataClass)
            throws BlockStoreException {
        if (block == null || block.getTransactions() == null || block.getTransactions().isEmpty()) {
            throw new BlockInvalidException(kind + " block has no transactions");
        }
        if (block.getTransactions().size() != 1) {
            throw new BlockInvalidException(kind + " block must contain exactly one transaction");
        }
        Transaction tx = block.getTransactions().get(0);
        if (!expectedDataClass.equals(tx.getDataClassName())) {
            throw new BlockInvalidException(kind + " block has unexpected data class "
                    + tx.getDataClassName());
        }
        if (tx.getData() == null) {
            throw new BlockInvalidException(kind + " block has no payload");
        }
        return tx.getData();
    }
}
