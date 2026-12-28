package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.TestParams;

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

        long slotOf(Block block) {
            return headerSlotOf(block);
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

    @Test
    public void phase1AdditiveSchemaColumnsAndSnapshotTablesPresent() {
        String ddl = ddl(BlockStoreInterface.StoreDomain.CORE);
        assertTrue(ddl.contains("slot bigint NOT NULL DEFAULT -1"),
                "blocks.slot is the R4/R27 retained selector source");
        assertTrue(ddl.contains("blockhash BYTEA"), "matching owner blockhash column (A.6)");
        assertTrue(ddl.contains("chainlength bigint"), "matching owner chainlength column (A.6)");

        String staging = ddl(BlockStoreInterface.StoreDomain.CORE);
        assertTrue(staging.contains("CREATE TABLE IF NOT EXISTS snapshot_staging"),
                "A.10 Node-local staging table is created in the core store");
        for (String column : List.of("snapshot_id", "store_name", "domain", "row_ordinal",
                "leaf_key", "leaf_value", "row_hash",
                "PRIMARY KEY (snapshot_id, store_name, domain, leaf_key)")) {
            assertTrue(staging.contains(column), "snapshot_staging missing " + column);
        }
        assertTrue(staging.contains("CREATE TABLE IF NOT EXISTS snapshot_apply_state"),
                "A.10 Node-local applied-marker table is created in the core store");
        for (String column : List.of("store_name", "applied_snapshot_id",
                "applied_checkpoint_hash", "applied_checkpoint_chainlength")) {
            assertTrue(staging.contains(column), "snapshot_apply_state missing " + column);
        }
    }

    @Test
    public void headerSlotOfUsesSignedBeaconSlotAndNeverReadsNonBeaconBody() throws Exception {
        TestParams params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Probe probe = new Probe(BlockStoreInterface.StoreDomain.CORE);

        Block nonBeacon = Block.createBlock(params, genesis, genesis);
        nonBeacon.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        Transaction corrupt = new Transaction(params);
        corrupt.setDataClassName(SlotDataCodec.CLASS_COMPACT);
        corrupt.setData(new byte[] { 1, 2, 3 }); // would throw if parsed
        nonBeacon.addTransaction(corrupt);
        assertEquals(-1L, probe.slotOf(nonBeacon),
                "non-BEACON blocks store exactly -1 without reading the body");

        Block beacon = Block.createBlock(params, genesis, genesis);
        beacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
        SlotData sd = new SlotData(4242L, 530L, 0L, genesis.getHash());
        beacon.addTransaction(SlotDataCodec.toTransaction(params, sd));
        assertEquals(4242L, probe.slotOf(beacon), "BEACON stores the signed SlotData slot");

        Block negative = Block.createBlock(params, genesis, genesis);
        negative.setBlockType(BlockType.BLOCKTYPE_BEACON);
        SlotData bad = new SlotData(-5L, 0L, 0L, genesis.getHash());
        negative.addTransaction(SlotDataCodec.toTransaction(params, bad));
        assertEquals(-1L, probe.slotOf(negative), "negative BEACON slot is recorded as missing (-1)");

        Block missing = Block.createBlock(params, genesis, genesis);
        missing.setBlockType(BlockType.BLOCKTYPE_BEACON);
        assertEquals(-1L, probe.slotOf(missing), "missing BEACON slot is recorded as -1");

        Block unparseable = Block.createBlock(params, genesis, genesis);
        unparseable.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction garbage = new Transaction(params);
        garbage.setDataClassName(SlotDataCodec.CLASS_COMPACT);
        garbage.setData(new byte[] { 9, 9, 9 });
        unparseable.addTransaction(garbage);
        assertEquals(-1L, probe.slotOf(unparseable), "unparseable BEACON slot is recorded as -1");
    }
}
