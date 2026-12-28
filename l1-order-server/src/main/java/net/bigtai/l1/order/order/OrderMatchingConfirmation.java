package net.bigtai.l1.order.order;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.bigtai.core.Block;
import net.bigtai.core.OrderExecutionResult;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.core.ConflictCandidate;
import net.bigtai.server.data.OrderMatchingResult;
import net.bigtai.l1.order.store.Orderresult;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.server.service.base.ServiceBaseOrder;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.l1.order.store.OrderBlockStore;
import net.bigtai.server.service.base.handler.OrderConfirmationExtension;
import net.bigtai.store.BlockStoreInterface;

/** L1-order confirmation of the beacon's virtual order-matching transaction. */
public class OrderMatchingConfirmation implements OrderConfirmationExtension {

    @Override
    public void confirmOrderMatching(ServiceBaseOrder base, BlockWrap blockWrap, boolean confirmation,
            BlockStoreInterface store) throws BlockStoreException {
        confirmOrderMatching(base, blockWrap, confirmation, store, null);
    }

    @Override
    public void confirmOrderMatching(ServiceBaseOrder base, BlockWrap blockWrap, boolean confirmation,
            BlockStoreInterface store, ReferenceVerdicts.Result verdict) throws BlockStoreException {
        Block block = blockWrap.getBlock();
        if (!confirmation) {
            // Unconfirmation must recompute the beacon's original match. Rows
            // this same beacon marked spent would otherwise look like orders
            // settled by an earlier beacon and be skipped by the matcher,
            // leaving them spent after the rollback. Restore the pre-settlement
            // spend state by beacon hash before regenerating.
            OrderBlockStore.of(store).clearOrderSettlementBySpender(block.getHash());
        }
        OrderMatchingResult result;
        try {
            result = verdict == null ? base.generateOrderMatching(block, store)
                    : base.generateOrderMatching(block, store, verdict);
        } catch (net.bigtai.exception.VerificationException.MissingDependencyException e) {
            if (!confirmation) {
                // Spend records were already cleared. Reporting success here
                // would leave the beacon's order confirmations/trade history
                // partially unwound; force the enclosing unwind to abort and
                // retry.
                throw new net.bigtai.exception.VerificationException.L1RollbackDependencyException(
                        "order rollback missing dependency: " + e.getMessage());
            }
            throw e;
        }
        if (confirmation) {
            for (OrderRecord order : result.getSpentOrders()) {
                order.setSpent(true);
                order.setSpenderBlockHash(block.getHash());
            }
            store.updateOrderSpent(result.getSpentOrders());
            store.updateOrderConfirmed(result.getRemainingOrders(), true);
            Long ownerChainlength = blockWrap.getBlockEvaluation() == null ? null
                    : Long.valueOf(blockWrap.getBlockEvaluation().getChainlength());
            base.addMatchingEvents(result, result.getOutputTx().getHashAsString(), block.getTimeSeconds(),
                    block.getHash().getBytes(), ownerChainlength, store);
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
