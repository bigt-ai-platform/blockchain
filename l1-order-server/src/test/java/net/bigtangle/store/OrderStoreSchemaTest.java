package net.bigtangle.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtangle.l1.order.store.OrderBlockStore;
import net.bigtangle.params.TestParams;

/** The l1-order store owns order, contract/EVM and security tables. */
public class OrderStoreSchemaTest {

    private static final class Probe extends OrderPostgreSQLFullBlockStore {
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
    public void orderStoreProvisionsOrderContractAndSecurityTables() {
        String all = ddl();
        assertTrue(all.contains("CREATE TABLE orders"), "order tables");
        assertTrue(all.contains("CREATE TABLE matching"), "order matching tables");
        assertTrue(all.contains("CREATE TABLE contractevent"), "contract event tables");
        assertTrue(all.contains("CREATE TABLE contractresult"), "contract result tables");
        assertTrue(all.contains("CREATE TABLE IF NOT EXISTS evm_receipt"), "EVM receipt tables");
        assertTrue(all.contains("CREATE TABLE IF NOT EXISTS security_snapshot"), "security snapshot tables");
        assertTrue(all.contains("CREATE TABLE IF NOT EXISTS security_entitlement"), "security entitlement tables");
    }

    @Test
    public void orderStoreImplementsBothCapabilities() {
        Probe store = new Probe();
        assertTrue(store instanceof OrderBlockStore);
        assertTrue(store instanceof net.bigtangle.l1.contract.store.ContractBlockStore);
        assertEquals(BlockStoreInterface.StoreDomain.ORDER, store.getStoreDomain());
    }
}
