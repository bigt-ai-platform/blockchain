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
import net.bigtai.exception.BlockStoreException;
import net.bigtai.store.BlockStoreInterface;

/** L1 connect logic for contract-event and contract-cancel blocks. */
public final class ContractConnectHelper {

    private ContractConnectHelper() {
    }

    public static void connectContractEventCancel(Block block, BlockStoreInterface store)
            throws BlockStoreException {
        try {
            ContractEventCancelInfo info = new ContractEventCancelInfo()
                    .parse(block.getTransactions().get(0).getData());
            ContractEventCancel record = new ContractEventCancel(info.getBlockHash());
            record.setBlockHash(block.getHash());
            ContractBlockStore.of(store).insertContractEventCancel(record);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    public static void connectContractEvent(Block block, BlockStoreInterface store) throws BlockStoreException {
        try {
            ContractEventInfo reqInfo = new ContractEventInfo().parse(block.getTransactions().get(0).getData());
            ContractEventRecord record = new ContractEventRecord(block.getHash(), Sha256Hash.ZERO_HASH,
                    reqInfo.getContractTokenid(), false, false, null, reqInfo.getOfferValue(),
                    reqInfo.getOfferTokenid(), reqInfo.getBeneficiaryAddress());
            List<ContractEventRecord> events = new ArrayList<>();
            events.add(record);
            ContractBlockStore.of(store).insertContractEvent(events);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
}
