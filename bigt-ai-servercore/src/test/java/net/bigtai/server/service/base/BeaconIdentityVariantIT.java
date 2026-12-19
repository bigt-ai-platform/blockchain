package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.BeaconCommitment;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.crypto.pq.PQConstants;
import net.bigtai.crypto.pq.PQScriptUtils;
import net.bigtai.crypto.pq.SignatureBundle;
import net.bigtai.exception.ProtocolException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.CasperService;
import net.bigtai.store.BlockStoreService;
import net.bigtai.store.PostgreSQLFullBlockStore;

/** 2026-12-23 review item 3: canonical beacon identity/variants over PostgreSQL. */
public class BeaconIdentityVariantIT {

    private static final String DB = "bigtangle_beacon_identity_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;
    private Block genesis;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
                Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + DB);
            s.execute("CREATE DATABASE " + DB);
        } catch (SQLException e) {
            Assumptions.abort("PostgreSQL not reachable: " + e.getMessage());
        }
        params = TestParams.get();
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void beaconIdentityIsStableAcrossSigningStorageAndReload() throws Exception {
        PQKey key = PQKey.createNew();
        Block beacon = signedBeacon(genesis, 3, key);
        Sha256Hash id = beacon.getHash();

        store.put(beacon);
        Block reloaded = store.get(id);
        assertEquals(id, reloaded.getHash(), "stored/reloaded beacon preserves its identity");

        // Re-signing the same semantic beacon with another signature preserves ID.
        SlotData sd = SlotDataCodec.of(beacon);
        Sha256Hash commitment = BeaconCommitment.compute(beacon, sd);
        sd.setProposerSignature(PQKey.createNew().sign(commitment).serialize());
        Transaction slotTx = slotTx(beacon);
        slotTx.setData(SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        beacon.invalidateTransactionHashes();
        assertEquals(id, beacon.getHash(), "a second signature over the same commitment has one ID");
    }

    @Test
    public void paddedSignatureBundleIsRejectedAndCannotPoisonTheValidBeacon() throws Exception {
        PQKey key = PQKey.createNew();
        Block valid = signedBeacon(genesis, 3, key);
        SlotData sd = SlotDataCodec.of(valid);
        Sha256Hash commitment = BeaconCommitment.compute(valid, sd);
        SignatureBundle authentic = SignatureBundle.deserialize(sd.getProposerSignature());
        List<SignatureBundle.Entry> entries = new ArrayList<>(authentic.entries());
        entries.add(new SignatureBundle.Entry(99, new byte[] { 1, 2, 3 }));
        byte[] padded = new SignatureBundle(entries).serialize();
        assertFalse(PQScriptUtils.verifyPQ(key.getPubKey(), padded, commitment),
                "an unknown-algorithm padding entry must not verify");

        Block badCopy = params.getDefaultSerializer().makeBlock(valid.unsafeBitcoinSerialize());
        SlotData badSd = SlotDataCodec.of(badCopy);
        badSd.setProposerSignature(padded);
        Transaction slotTx = slotTx(badCopy);
        slotTx.setData(SlotDataCodec.encodeCompact(badSd));
        slotTx.resetHash();
        badCopy.invalidateTransactionHashes();
        assertEquals(valid.getHash(), badCopy.getHash(),
                "the semantic identity ignores the proposer signature encoding");
        assertFalse(PQScriptUtils.verifyPQ(key.getPubKey(),
                SlotDataCodec.of(badCopy).getProposerSignature(), commitment));

        // The production beacon verifier rejects the padded copy through its
        // canonical SlotData/transaction check (before any election lookup).
        assertFalse(new net.bigtai.server.service.base.ServiceBaseCheck(null, params, null, null)
                .verifyProposerSignature(badCopy, store),
                "the real beacon verifier must reject a non-canonical padded signature");
        // A signature-level rejection is cached by wire bytes, not semantic ID.
        BlockStoreService.markRejected(badCopy, store, "bad signature");
        assertTrue(BlockStoreService.isRejected(badCopy, store));
        assertFalse(BlockStoreService.isRejected(valid, store),
                "the valid wire encoding of the same semantic beacon must stay admissible");
        store.put(valid);
        assertEquals(valid.getHash(), store.get(valid.getHash()).getHash());
    }

    @Test
    public void nonMinimalHeaderEncodingIsRejectedBeforeAdmission() throws Exception {
        Block beacon = signedBeacon(genesis, 3, PQKey.createNew());
        byte[] raw = beacon.unsafeBitcoinSerialize();
        int typeLenOffset = 4 + 32 * 3 + 8 + 8;
        byte[] variant = new byte[raw.length + 2];
        System.arraycopy(raw, 0, variant, 0, typeLenOffset);
        variant[typeLenOffset] = (byte) 0xfd;
        variant[typeLenOffset + 1] = 0x10;
        variant[typeLenOffset + 2] = 0x00;
        System.arraycopy(raw, typeLenOffset + 1, variant, typeLenOffset + 3,
                raw.length - typeLenOffset - 1);
        assertThrows(ProtocolException.class, () -> params.getDefaultSerializer().makeBlock(variant));
    }

    private Block signedBeacon(Block parent, long slot, PQKey signer) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(1);
        block.setTime(parent.getTimeSeconds() + 10);
        RewardInfo ri = new RewardInfo(parent.getHash(), new HashSet<>(), 1L);
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        block.addTransaction(rtx);
        SlotData sd = new SlotData(slot, params.getEpochForSlot(slot), 0, parent.getHash());
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        Transaction slotTx = SlotDataCodec.toTransaction(params, sd);
        block.addTransaction(slotTx);
        sd.setProposerSignature(new byte[0]);
        slotTx.setData(SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        block.invalidateTransactionHashes();
        sd.setProposerReveal(net.bigtai.server.service.RandaoService
                .bootstrapProposerReveal(signer.getPubKey(), sd.getSlot()));
        sd.setProposerSignature(signer.sign(BeaconCommitment.compute(block, sd)).serialize());
        slotTx.setData(SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        block.invalidateTransactionHashes();
        return block;
    }

    private static Transaction slotTx(Block block) {
        for (Transaction tx : block.getTransactions()) {
            if (SlotDataCodec.isSlotData(tx.getDataClassName())) {
                return tx;
            }
        }
        throw new IllegalStateException("no SlotData transaction");
    }
}
