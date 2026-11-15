package net.bigtangle.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtangle.l1.contract.store.ContractBlockStore;
import net.bigtangle.params.TestParams;

/** The l1-contract store owns the contract/EVM tables, not the security schema. */
public class ContractStoreSchemaTest {

    private static final class Probe extends ContractPostgreSQLFullBlockStore {
        Probe() {
            super(TestParams.get(), null);
        }

        List<String> ddl() {
            return getCreateTablesSQL();
        }
    }

    private String ddl() {
        return String.join("\n", new Probe().ddl());
    }

    @Test
    public void contractStoreProvisionsContractAndEvmTables() {
        String all = ddl();
        assertTrue(all.contains("CREATE TABLE contractevent"));
        assertTrue(all.contains("CREATE TABLE contractresult"));
        assertTrue(all.contains("CREATE TABLE IF NOT EXISTS evm_receipt"));
        assertTrue(all.contains("CREATE TABLE orders"), "reward pipeline tables stay available");
        assertFalse(all.contains("CREATE TABLE orderresult"), "order results are owned by l1-order");
        assertFalse(all.contains("security_snapshot"), "security is owned by l1-order");
        assertFalse(all.contains("security_entitlement"), "security is owned by l1-order");
    }

    @Test
    public void contractStoreImplementsContractCapability() {
        Probe store = new Probe();
        assertTrue(store instanceof ContractBlockStore);
        assertEquals(BlockStoreInterface.StoreDomain.CONTRACT, store.getStoreDomain());
    }
}
