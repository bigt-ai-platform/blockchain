package net.bigtangle.l1.order.order;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.bigtangle.core.Block;
import net.bigtangle.core.OrderExecutionResult;
import net.bigtangle.core.OrderRecord;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.server.core.BlockWrap;
import net.bigtangle.server.core.ConflictCandidate;
import net.bigtangle.server.data.OrderMatchingResult;
import net.bigtangle.l1.order.store.Orderresult;
import net.bigtangle.server.service.base.ServiceBaseConfirmation;
import net.bigtangle.server.service.base.ServiceBaseOrder;
import net.bigtangle.l1.order.store.OrderBlockStore;
import net.bigtangle.server.service.base.handler.OrderConfirmationExtension;
import net.bigtangle.store.BlockStoreInterface;

/** L1-order confirmation of the beacon's virtual order-matching transaction. */
public class OrderMatchingConfirmation implements OrderConfirmationExtension {

    @Override
    public void confirmOrderMatching(ServiceBaseOrder base, BlockWrap blockWrap, boolean confirmation,
            BlockStoreInterface store) throws BlockStoreException {
        Block block = blockWrap.getBlock();
        OrderMatchingResult result = base.generateOrderMatching(block, store);
        if (confirmation) {
            for (OrderRecord order : result.getSpentOrders()) {
                order.setSpent(true);
                order.setSpenderBlockHash(block.getHash());
            }
            store.updateOrderSpent(result.getSpentOrders());
            store.updateOrderConfirmed(result.getRemainingOrders(), true);
            base.addMatchingEvents(result, result.getOutputTx().getHashAsString(), block.getTimeSeconds(), store);
        } else {
            Set<OrderRecord> updateOrder = new HashSet<>(result.getSpentOrders());
            for (OrderRecord order : updateOrder) {
                order.setSpent(false);
                order.setSpenderBlockHash(null);
            }
            store.updateOrderSpent(updateOrder);
            store.updateOrderConfirmed(result.getRemainingOrders(), false);
            base.removeMatchingEvents(result.getOutputTx().getHash(), store);
        }
    }

    @Override
    public long conflictDependency(ServiceBaseConfirmation base, ConflictCandidate candidate,
            boolean checkChainlength, BlockStoreInterface store) throws BlockStoreException {
        OrderExecutionResult connected = candidate.getConflictPoint().getConnectedOrderExecute();
        List<Orderresult> allWithPrev = OrderBlockStore.of(store).getOrderresultWithPrev(connected.getPrevblockhash());
        for (Orderresult result : allWithPrev) {
            if (!candidate.getBlock().getBlockHash().equals(result.getBlockHash())
                    && !candidate.getBlock().getBlockHash().equals(result.getSpenderBlockHash())) {
                if (checkChainlength) {
                    if (result.getChainlength() > 0) {
                        return result.getChainlength();
                    }
                } else {
                    if (result.getChainlength() > 0) {
                        return result.getChainlength();
                    }
                    if (result.isConfirmed()) {
                        return ServiceBaseConfirmation.ConflictWithConfirmed;
                    }
                }
            }
        }
        for (Orderresult result : allWithPrev) {
            if (candidate.getBlock().getBlockHash().equals(result.getBlockHash())) {
                return ServiceBaseConfirmation.NoConflict;
            }
        }
        return checkReferencedBlocks(base, connected.getReferencedBlocks(), checkChainlength, store);
    }

    @Override
    public boolean usedConfirmed(ConflictCandidate candidate, BlockStoreInterface store) throws BlockStoreException {
        OrderExecutionResult connected = candidate.getConflictPoint().getConnectedOrderExecute();
        if (Sha256Hash.ZERO_HASH.equals(connected.getPrevblockhash())) {
            return true;
        }
        Orderresult result = OrderBlockStore.of(store).getOrderResult(connected.getPrevblockhash());
        return result != null && result.isConfirmed();
    }

    @Override
    public BlockWrap spendingBlock(ServiceBaseConfirmation base, ConflictCandidate candidate,
            BlockStoreInterface store) throws BlockStoreException {
        OrderExecutionResult connected = candidate.getConflictPoint().getConnectedOrderExecute();
        Sha256Hash spender = connected.getSpenderBlockHash();
        return spender == null ? null : base.getBlockWrap(spender, store);
    }

    private long checkReferencedBlocks(ServiceBaseConfirmation base, Set<Sha256Hash> referencedBlocks,
            boolean checkChainlength, BlockStoreInterface store) throws BlockStoreException {
        for (Sha256Hash ref : referencedBlocks) {
            BlockWrap refBlock = base.getBlockWrap(ref, store);
            if (refBlock == null) {
                return ServiceBaseConfirmation.NoConflict;
            }
            for (ConflictCandidate referenced : refBlock.toConflictCandidates()) {
                long check = base.hasConflictDependencyChainlength(referenced, checkChainlength, store);
                if (check > ServiceBaseConfirmation.NoConflict) {
                    return check;
                }
            }
        }
        return ServiceBaseConfirmation.NoConflict;
    }
}
