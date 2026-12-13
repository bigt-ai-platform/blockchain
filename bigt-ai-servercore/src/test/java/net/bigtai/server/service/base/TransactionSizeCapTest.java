package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * 2026-12-21 review item 15: a transaction is capped in consensus. Every
 * signature re-hashes the whole transaction, so one huge payload can make one
 * block unbounded work for a flat fee.
 */
class TransactionSizeCapTest {

    @Test
    void anOversizedTransactionIsRejected() {
        Transaction tx = new Transaction(new TestParams());
        tx.setData(new byte[NetworkParameters.MAX_TX_BYTES + 1]);
        assertTrue(ServiceBaseCheck.transactionTooLarge(tx));
    }

    @Test
    void anOrdinaryTransactionIsAccepted() {
        Transaction tx = new Transaction(new TestParams());
        tx.setData(new byte[1024]);
        assertFalse(ServiceBaseCheck.transactionTooLarge(tx));
    }
}
