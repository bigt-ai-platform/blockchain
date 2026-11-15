package net.bigtangle.store;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtangle.params.TestParams;

/**
 * The shared servercore store is chain-agnostic: it never provisions the
 * contract/EVM schema, regardless of the configured domain. Contract tables are
 * owned by {@code ContractStoreBase} in l1-order and covered by the module
 * schema tests there.
 */
public class CoreStoreSchemaTest {

    private static final class Probe extends PostgreSQLFullBlockStore {
        Probe(BlockStoreInterface.StoreDomain domain) {
            super(TestParams.get(), null);
            setStoreDomain(domain);
        }

        List<String> ddl() {
            return getCreateTablesSQL();
        }

        List<String> indexes() {
            return getCreateIndexesSQL();
        }
    }

    private String ddl(BlockStoreInterface.StoreDomain domain) {
        return String.join("\n", new Probe(domain).ddl());
    }

    @Test
    public void sharedStoreNeverCreatesContractTables() {
        for (BlockStoreInterface.StoreDomain domain : BlockStoreInterface.StoreDomain.values()) {
            String ddl = ddl(domain);
            assertFalse(ddl.contains("CREATE TABLE contractevent"),
                    "shared store must not create contractevent for " + domain);
            assertFalse(ddl.contains("CREATE TABLE contractresult"),
                    "shared store must not create contractresult for " + domain);
            assertFalse(ddl.contains("CREATE TABLE IF NOT EXISTS evm_receipt"),
                    "shared store must not create evm_receipt for " + domain);
            assertFalse(ddl.contains("CREATE TABLE orderresult"),
                    "shared store must not create orderresult for " + domain);
        }
    }

    @Test
    public void coreStoreKeepsRewardPipelineTables() {
        String ddl = ddl(BlockStoreInterface.StoreDomain.CORE);
        assertTrue(ddl.contains("CREATE TABLE orders"), "L0 keeps orders for the reward pipeline");
        assertTrue(ddl.contains("CREATE TABLE matching"), "L0 keeps matching for the reward pipeline");
        assertTrue(ddl.contains("CREATE TABLE blocks"), "L0 creates blocks");
    }

    @Test
    public void posStateKeyIndexesCoverLargeKeys() {
        String idx = String.join("\n", new Probe(BlockStoreInterface.StoreDomain.CORE).indexes());
        assertTrue(idx.contains("pos_state_md5key_idx ON pos_state (md5(key))"),
                "equality reads on multi-KB pos_state keys need the md5(key) index");
        assertTrue(idx.contains("pos_state_service_keyhead_idx ON pos_state (service, (left(key, "
                + DatabaseFullBlockStore.POS_STATE_KEY_HEAD_LEN + ")) text_pattern_ops)"),
                "prefix reads need the (service, key-head) index with matching head length");
    }
}
