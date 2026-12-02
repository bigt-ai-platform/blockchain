package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.store.BlockStoreInterface;

/**
 * L0-3: the confirm-time signature re-check must not turn a store read
 * failure into "valid". One node with a transient DB error used to confirm a
 * forged-signature transfer that every other node left out.
 */
class TransactionSignatureCheckFailClosedTest {

    @Test
    void aReadFailureDefersInsteadOfAccepting() throws Exception {
        NetworkParameters params = TestParams.get();
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null, null);

        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.addInput(Sha256Hash.ZERO_HASH, Sha256Hash.of("funding".getBytes(StandardCharsets.UTF_8)), 0,
                new Script(new byte[] {}));
        block.addTransaction(tx);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutputs(anyList())).thenThrow(new BlockStoreException("connection reset"));

        assertThrows(VerificationException.MissingDependencyException.class,
                () -> check.transactionSignaturesValid(block, store));
    }
}
