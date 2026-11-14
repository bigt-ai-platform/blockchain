package net.bigtangle.l1.order.order;

import java.util.HashSet;
import java.util.Set;

import net.bigtangle.core.Block;
import net.bigtangle.core.OrderRecord;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.server.core.BlockWrap;
import net.bigtangle.server.data.OrderMatchingResult;
import net.bigtangle.server.service.base.ServiceBaseOrder;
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
}
