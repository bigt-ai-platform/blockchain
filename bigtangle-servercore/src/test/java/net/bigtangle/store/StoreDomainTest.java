package net.bigtangle.store;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtangle.params.TestParams;

/**
 * Verifies the shared store's domain split: Layer 0 keeps the order tables the
 * reward pipeline reads, but the contract/EVM schema is never provisioned here.
 * Module stores ({@code OrderPostgreSQLFullBlockStore},
 * {@code ContractPostgreSQLFullBlockStore}) extend {@code ContractStoreBase}
 * and are covered by their own schema tests.
 *
 * <p>Asserts on the DDL each domain produces; runs without a database.
 */
public class StoreDomainTest {

    private static final String ORDER_TABLE = "CREATE TABLE orders";
    private static final String MATCHING_TABLE = "CREATE TABLE matching";
    private static final String CORE_BLOCKS_TABLE = "CREATE TABLE blocks";
    private static final String CORE_OUTPUTS_TABLE = "CREATE TABLE outputs";

    /** A Postgres store subclass exposing the protected DDL for testing. */
    private static final class DdlProbe extends PostgreSQLFullBlockStore {
        DdlProbe(Connection conn, BlockStoreInterface.StoreDomain domain) {
            super(TestParams.get(), conn);
            setStoreDomain(domain);
        }

        List<String> ddl() {
            return getCreateTablesSQL();
        }

        List<String> indexes() {
            return getCreateIndexesSQL();
        }
    }

    private String allDdl(BlockStoreInterface.StoreDomain domain) {
        return String.join("\n", new DdlProbe(null, domain).ddl());
    }

    @Test
    public void sharedStoreNeverCreatesContractTables() {
        for (BlockStoreInterface.StoreDomain domain : BlockStoreInterface.StoreDomain.values()) {
            String all = allDdl(domain);
            assertFalse(all.contains("CREATE TABLE contractevent"),
                    "shared store must not create contractevent for " + domain);
            assertFalse(all.contains("CREATE TABLE contractresult"),
                    "shared store must not create contractresult for " + domain);
            assertFalse(all.contains("CREATE TABLE IF NOT EXISTS evm_receipt"),
                    "shared store must not create evm_receipt for " + domain);
            assertFalse(all.contains("CREATE TABLE orderresult"),
                    "shared store must not create orderresult for " + domain);
        }
    }

    @Test
    public void coreStoreKeepsOrderTablesForTheRewardPipeline() {
        String all = allDdl(BlockStoreInterface.StoreDomain.CORE);
        assertTrue(all.contains(CORE_BLOCKS_TABLE), "core store must create blocks");
        assertTrue(all.contains(CORE_OUTPUTS_TABLE), "core store must create outputs");
        // The reward pipeline (epoch rewards) reads the order book on every
        // layer, so order tables are always present — even on Layer 0.
        assertTrue(all.contains(ORDER_TABLE), "core store keeps order tables for the reward pipeline");
        assertTrue(all.contains(MATCHING_TABLE), "core store keeps matching for the reward pipeline");
    }
}
