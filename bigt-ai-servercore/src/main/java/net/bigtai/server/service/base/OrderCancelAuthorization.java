package net.bigtai.server.service.base;

import java.io.IOException;
import java.util.Arrays;

import net.bigtai.core.Block;
import net.bigtai.core.OrderCancelInfo;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.crypto.pq.PQScriptUtils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException.MissingDependencyException;
import net.bigtai.store.BlockStoreInterface;

/**
 * One ORDER cancellation authorization verdict for both the matcher and the
 * confirmation handler.
 *
 * <p>Below activation the historical rule applies: the transaction signature
 * over {@code tx.getHash()}. Above activation the committed owner authorization
 * in {@code OrderCancelInfo} data decides, so the verdict depends only on bytes
 * covered by the transaction/block hash. A missing target order or beneficiary
 * key is a retryable dependency, never "unauthorized": returning false there
 * would let a node with the missing row apply a refund while a node without it
 * does not.</p>
 */
public final class OrderCancelAuthorization {

    private OrderCancelAuthorization() {
    }

    public static boolean isAuthorized(Block cancelBlock, BlockStoreInterface store, boolean hardened)
            throws BlockStoreException {
        if (cancelBlock == null || cancelBlock.getTransactions().isEmpty()) {
            return false;
        }
        Transaction tx = cancelBlock.getTransactions().get(0);
        if (tx.getData() == null) {
            return false;
        }
        OrderCancelInfo info;
        try {
            info = new OrderCancelInfo().parse(tx.getData());
        } catch (IOException e) {
            return false;
        }
        if (info.getBlockHash() == null) {
            return false;
        }
        OrderRecord order = store.getOrder(info.getBlockHash(), Sha256Hash.ZERO_HASH);
        if (order == null || order.getBeneficiaryPubKey() == null) {
            throw new MissingDependencyException(
                    "order cancellation target/owner unavailable " + info.getBlockHash());
        }
        if (hardened) {
            byte[] signerPubKey = info.getSignerPubKey();
            byte[] authorization = info.getAuthorization();
            if (signerPubKey == null || authorization == null
                    || !Arrays.equals(signerPubKey, order.getBeneficiaryPubKey())) {
                return false;
            }
            return PQScriptUtils.verifyPQ(signerPubKey, authorization,
                    OrderCancelInfo.authorizationHash(info.getBlockHash()));
        }
        byte[] signature = tx.getDataSignature();
        return signature != null
                && PQScriptUtils.verifyPQ(order.getBeneficiaryPubKey(), signature, tx.getHash());
    }
}
