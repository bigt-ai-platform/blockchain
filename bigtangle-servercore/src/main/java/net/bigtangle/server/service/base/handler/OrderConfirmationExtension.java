package net.bigtangle.server.service.base.handler;

import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.server.core.BlockWrap;
import net.bigtangle.server.service.base.ServiceBaseOrder;
import net.bigtangle.store.BlockStoreInterface;

/** Chain-module hook for order-matching confirmation on a beacon block. */
public interface OrderConfirmationExtension {

    void confirmOrderMatching(ServiceBaseOrder base, BlockWrap block, boolean confirmation,
            BlockStoreInterface store) throws BlockStoreException;
}
