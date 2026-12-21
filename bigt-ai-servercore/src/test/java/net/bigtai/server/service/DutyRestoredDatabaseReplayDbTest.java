package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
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

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.ValidatorPubkeyIndex;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.store.GenesisValidatorSeeds;
import net.bigtai.utils.Json;

/**
 * C1 (2026-12-21 review): a validator node whose database was restored from a
 * peer has the chain but no local duty guard row. It must not treat a missing
 * row on a live chain as a fresh validator and re-sign a conflicting vote for
 * an already-signed target epoch (the observed mesh stage-5 double vote).
 */
public class DutyRestoredDatabaseReplayDbTest {

    private static final String DB = "bigtangle_duty_restore_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;
    private Block genesis;

    @BeforeEach
    public void setUp() throws Exception {
        params = TestParams.get();
        CasperService.useAttestationPolicy(params);
        genesis = UtilGeneseBlock.createGenesis(params);
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD)) {
            try (Statement s = maintenance.createStatement()) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + DB);
                s.execute("CREATE DATABASE " + DB);
            }
        } catch (SQLException e) {
            Assumptions.assumeTrue(false, "PostgreSQL not reachable: " + e.getMessage());
            return;
        }
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        store.put(genesis);
    }

    /**
     * Confirm the signed attestation inside a beacon at chainlength 1, so the
     * chain-visible duty history is real and the store has history past genesis.
     */
    private Block confirmVoteInBeacon(AttestationData signed) throws Exception {
        return confirmVoteInBeacon(signed, 1L);
    }

    private Block confirmVoteInBeacon(AttestationData signed, long chainlength) throws Exception {
        Block beacon = Block.createBlock(params, genesis, genesis);
        beacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(genesis.getHash());
        ri.setBlocks(new HashSet<>());
        Transaction rewardTx = new Transaction(params);
        rewardTx.setData(ri.toByteArray());
        beacon.addTransaction(rewardTx);
        SlotData sd = new SlotData(params.getSlotsPerEpoch(), 1L, 0L, genesis.getHash());
        sd.setAttestations(new ArrayList<>(List.of(signed)));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        beacon.addTransaction(SlotDataCodec.toTransaction(params, sd));
        store.put(beacon);
        store.insertReward(beacon.getHash(), genesis.getHash(), chainlength);
        store.updateRewardConfirmed(beacon.getHash(), true);
        return beacon;
    }

    @AfterEach
    public void tearDown() throws Exception {
        System.clearProperty("pos.duty.migrateLegacy");
        System.clearProperty("pos.duty.migrateLegacyFloorEpoch");
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void aRestoredDatabaseOnALiveChainRefusesToReplayTheSameTargetEpoch() throws Exception {
        PQKey key = PQKey.createNew();
        ValidatorPubkeyIndex.register(key.getPubKey());
        StakeRecord stake = new StakeRecord(key.getPubKey(), StakeService.MIN_STAKE,
                key.getPubKeyHash());
        stake.setBlockHash(genesis.getHash());
        stake.setActivatedEpoch(0);
        store.saveStakeDeposit(stake);

        AttestationData signed = vote(key, 0, 1, "head-a");
        AttestationSigner.sign(signed, key, params);
        ValidatorDutyService duty = new ValidatorDutyService();
        assertTrue(duty.reserveAttestation(signed, store), "first vote is signed");
        Block beacon = confirmVoteInBeacon(signed);
        // Pretend the vote was confirmed/embedded so the chain carries the history.
        store.savePosState("attestation",
                CasperService.attestationKey(signed.getSlot(), key.getPubKey()),
                Json.jsonmapper().writeValueAsBytes(signed));
        assertNotNull(store.get(beacon.getHash()));

        String guardKey = "attestation_guard_" + Sha256Hash.of(key.getPubKey());
        assertNotNull(store.getPosState("duty", guardKey));
        // Restore from an empty database copy: chain state is present, duty rows are not.
        store.deletePosState("duty", guardKey);
        store.deletePosState("duty", "attested");
        assertNull(store.getPosState("duty", guardKey));

        ValidatorDutyService restored = new ValidatorDutyService();
        AttestationData replay = vote(key, 0, 1, "head-b");
        assertFalse(restored.reserveAttestation(replay, store),
                "a restored validator must not sign a conflicting vote for an already-signed target epoch");
        assertNull(store.getPosState("duty", guardKey),
                "a refused vote must not seed the guard row");
        assertFalse(store.getPosStateByService("slash").containsKey("0"),
                "no local slash vote record is produced by the refusal");
        assertTrue(store.getPosStateByService("posslash").isEmpty(),
                "no slash ledger row is produced by the refusal");
        assertTrue(store.getPosStateByService("posslash_ev").isEmpty(),
                "no slash evidence row is produced by the refusal");
        assertTrue(store.getPosStateByService("slashout").isEmpty(),
                "no slash outcome row is produced by the refusal");
    }

    @Test
    public void anExplicitOperatorFloorControlsRestoredDatabaseMigration() throws Exception {
        PQKey key = PQKey.createNew();
        ValidatorPubkeyIndex.register(key.getPubKey());
        StakeRecord stake = new StakeRecord(key.getPubKey(), StakeService.MIN_STAKE,
                key.getPubKeyHash());
        stake.setBlockHash(genesis.getHash());
        stake.setActivatedEpoch(0);
        store.saveStakeDeposit(stake);

        AttestationData signed = vote(key, 1, 2, "head-a");
        AttestationSigner.sign(signed, key, params);
        ValidatorDutyService duty = new ValidatorDutyService();
        assertTrue(duty.reserveAttestation(signed, store));
        confirmVoteInBeacon(signed);
        String guardKey = "attestation_guard_" + Sha256Hash.of(key.getPubKey());
        store.deletePosState("duty", guardKey);
        store.deletePosState("duty", "attested");

        System.setProperty("pos.duty.migrateLegacy", "true");
        System.setProperty("pos.duty.migrateLegacyFloorEpoch", "2");
        ValidatorDutyService blocked = new ValidatorDutyService();
        assertFalse(blocked.reserveAttestation(vote(key, 1, 2, "head-b"), store),
                "a target epoch at or below the operator floor must be refused");
        assertNull(store.getPosState("duty", guardKey));

        System.setProperty("pos.duty.migrateLegacyFloorEpoch", "1");
        ValidatorDutyService migrated = new ValidatorDutyService();
        AttestationData replay = vote(key, 1, 2, "head-c");
        assertTrue(migrated.reserveAttestation(replay, store),
                "target epoch 2 is strictly above the explicit floor 1");
        assertNotNull(store.getPosState("duty", guardKey),
                "the explicit migration installs the per-key guard");
        assertFalse(migrated.reserveAttestation(vote(key, 1, 2, "head-d"), store),
                "once installed, the normal same-target-epoch guard refuses a second vote");
    }

    @Test
    public void aFreshValidatorWithNoChainVisibleVotesStillSignsOnALiveChain() throws Exception {
        PQKey other = PQKey.createNew();
        ValidatorPubkeyIndex.register(other.getPubKey());
        AttestationData otherVote = vote(other, 0, 1, "other-head");
        AttestationSigner.sign(otherVote, other, params);
        confirmVoteInBeacon(otherVote);

        // Genuinely fresh activation: the stake record only becomes active AFTER
        // the confirmed chain epoch, so this key cannot have signed anything in
        // the chain's history. A missing duty row is safe to seed.
        PQKey fresh = PQKey.createNew();
        ValidatorPubkeyIndex.register(fresh.getPubKey());
        StakeRecord stake = new StakeRecord(fresh.getPubKey(), StakeService.MIN_STAKE,
                fresh.getPubKeyHash());
        stake.setBlockHash(genesis.getHash());
        long chainEpoch = SlotService.currentChainEpoch(store, params.getSlotsPerEpoch());
        stake.setActivatedEpoch(chainEpoch + 1);
        store.saveStakeDeposit(stake);

        AttestationData first = vote(fresh, 0, 1, "fresh-head");
        AttestationSigner.sign(first, fresh, params);
        ValidatorDutyService duty = new ValidatorDutyService();
        assertTrue(duty.reserveAttestation(first, store),
                "a validator with no chain-visible prior vote must still bootstrap");
        String guardKey = "attestation_guard_" + Sha256Hash.of(fresh.getPubKey());
        assertNotNull(store.getPosState("duty", guardKey));
        assertFalse(duty.reserveAttestation(vote(fresh, 0, 1, "fresh-conflict"), store),
                "after bootstrapping, the same-target-epoch guard applies normally");
    }

    @Test
    public void anActivationEpochValidatorWithAConfirmedPriorVoteStillFailsClosed() throws Exception {
        long slotsPerEpoch = params.getSlotsPerEpoch();
        PQKey key = PQKey.createNew();
        ValidatorPubkeyIndex.register(key.getPubKey());
        StakeRecord stake = new StakeRecord(key.getPubKey(), StakeService.MIN_STAKE,
                key.getPubKeyHash());
        stake.setBlockHash(genesis.getHash());
        stake.setActivatedEpoch(1L);
        store.saveStakeDeposit(stake);

        // At chain epoch 0 the activation epoch is still in the future, so this
        // key has no signing window and may seed its guard.
        AttestationData signed = vote(key, 0, 1, "head-a");
        AttestationSigner.sign(signed, key, params);
        ValidatorDutyService duty = new ValidatorDutyService();
        assertTrue(duty.reserveAttestation(signed, store),
                "precondition: a future-activation key signs before its activation epoch");

        // Confirm the vote so the chain is now at the activation epoch itself.
        confirmVoteInBeacon(signed, slotsPerEpoch);
        assertEquals(1L, SlotService.currentChainEpoch(store, slotsPerEpoch),
                "precondition: current chain epoch equals the activation epoch");

        String guardKey = "attestation_guard_" + Sha256Hash.of(key.getPubKey());
        store.deletePosState("duty", guardKey);
        store.deletePosState("duty", "attested");

        ValidatorDutyService restored = new ValidatorDutyService();
        assertFalse(restored.reserveAttestation(vote(key, 0, 1, "head-b"), store),
                "a key in its activation epoch must not auto-seed over confirmed prior history");
        assertNull(store.getPosState("duty", guardKey),
                "a refused vote must not seed the guard row");
    }

    @Test
    public void anActivationEpochValidatorWithAnUnconfirmedPriorVoteStillFailsClosed() throws Exception {
        long slotsPerEpoch = params.getSlotsPerEpoch();
        PQKey key = PQKey.createNew();
        ValidatorPubkeyIndex.register(key.getPubKey());
        StakeRecord stake = new StakeRecord(key.getPubKey(), StakeService.MIN_STAKE,
                key.getPubKeyHash());
        stake.setBlockHash(genesis.getHash());
        stake.setActivatedEpoch(1L);
        store.saveStakeDeposit(stake);

        AttestationData signed = vote(key, 0, 1, "head-a");
        AttestationSigner.sign(signed, key, params);
        ValidatorDutyService duty = new ValidatorDutyService();
        assertTrue(duty.reserveAttestation(signed, store),
                "precondition: a future-activation key signs before its activation epoch");

        // Another validator confirms the chain into epoch 1 (the activation epoch).
        PQKey anchor = PQKey.createNew();
        ValidatorPubkeyIndex.register(anchor.getPubKey());
        AttestationData anchorVote = vote(anchor, 0, 1, "anchor-head");
        AttestationSigner.sign(anchorVote, anchor, params);
        confirmVoteInBeacon(anchorVote, slotsPerEpoch);
        assertEquals(1L, SlotService.currentChainEpoch(store, slotsPerEpoch),
                "precondition: current chain epoch equals the activation epoch");

        // The key's prior vote is only in an unconfirmed beacon (a losing branch).
        store.put(unconfirmedBeaconEmbedding(signed));
        String guardKey = "attestation_guard_" + Sha256Hash.of(key.getPubKey());
        store.deletePosState("duty", guardKey);
        store.deletePosState("duty", "attested");

        ValidatorDutyService restored = new ValidatorDutyService();
        assertFalse(restored.reserveAttestation(vote(key, 0, 1, "head-b"), store),
                "a key in its activation epoch must not auto-seed when its prior vote is unconfirmed");
        assertNull(store.getPosState("duty", guardKey),
                "a refused vote must not seed the guard row");
    }

    @Test
    public void aGenesisSeedInsideTheBootstrapEpochWindowWithAPriorVoteStillFailsClosed()
            throws Exception {
        long slotsPerEpoch = params.getSlotsPerEpoch();
        PQKey key = PQKey.createNew();
        ValidatorPubkeyIndex.register(key.getPubKey());
        StakeRecord seed = new StakeRecord(key.getPubKey(), StakeService.MIN_STAKE,
                key.getPubKeyHash());
        seed.setBlockHash(null);
        seed.setTxHash(GenesisValidatorSeeds.seedMarker(key.getPubKey()));
        seed.setActivatedEpoch(0L);
        assertTrue(StakeService.isGenesisSeed(seed), "precondition: block-less genesis seed");
        store.saveStakeDeposit(seed);

        AttestationData signed = vote(key, 0, 1, "head-a");
        AttestationSigner.sign(signed, key, params);
        ValidatorDutyService duty = new ValidatorDutyService();
        assertTrue(duty.reserveAttestation(signed, store),
                "precondition: a genesis seed signs while the chain has no confirmed history");

        // Chain epoch 2 is inside the old genesis-seed bootstrap window.
        confirmVoteInBeacon(signed, 2L * slotsPerEpoch);
        assertEquals(2L, SlotService.currentChainEpoch(store, slotsPerEpoch),
                "precondition: chain epoch 2");

        String guardKey = "attestation_guard_" + Sha256Hash.of(key.getPubKey());
        store.deletePosState("duty", guardKey);
        store.deletePosState("duty", "attested");

        ValidatorDutyService restored = new ValidatorDutyService();
        assertFalse(restored.reserveAttestation(vote(key, 0, 1, "head-b"), store),
                "a genesis seed with confirmed prior history must not auto-seed inside epochs 1-2");
        assertNull(store.getPosState("duty", guardKey),
                "a refused vote must not seed the guard row");
    }

    @Test
    public void aPriorVoteOnlyInAnUnconfirmedBeaconStillFailsClosed() throws Exception {
        PQKey key = PQKey.createNew();
        ValidatorPubkeyIndex.register(key.getPubKey());
        StakeRecord stake = new StakeRecord(key.getPubKey(), StakeService.MIN_STAKE,
                key.getPubKeyHash());
        stake.setBlockHash(genesis.getHash());
        stake.setActivatedEpoch(0);
        store.saveStakeDeposit(stake);

        // The key signs its first vote while the chain has no confirmed history
        // yet (the local guard row exists at that point).
        AttestationData signed = vote(key, 0, 1, "head-a");
        AttestationSigner.sign(signed, key, params);
        ValidatorDutyService duty = new ValidatorDutyService();
        assertTrue(duty.reserveAttestation(signed, store), "precondition: first vote signed");

        // A live confirmed chain exists (from another validator's vote).
        PQKey anchor = PQKey.createNew();
        ValidatorPubkeyIndex.register(anchor.getPubKey());
        AttestationData anchorVote = vote(anchor, 0, 1, "anchor-head");
        AttestationSigner.sign(anchorVote, anchor, params);
        Block anchorBeacon = confirmVoteInBeacon(anchorVote);
        assertEquals(1L, store.getRewardChainLength(anchorBeacon.getHash()),
                "precondition: the confirmed chain has history past genesis");

        // The key's own prior vote is only in an UNCONFIRMED beacon (a losing
        // branch), then its local duty rows are lost.
        store.put(unconfirmedBeaconEmbedding(signed));
        String guardKey = "attestation_guard_" + Sha256Hash.of(key.getPubKey());
        store.deletePosState("duty", guardKey);
        store.deletePosState("duty", "attested");

        ValidatorDutyService restored = new ValidatorDutyService();
        assertFalse(restored.reserveAttestation(vote(key, 0, 1, "head-b"), store),
                "an active validator with no chain-visible vote must still fail closed");
        assertNull(store.getPosState("duty", guardKey),
                "a refused vote must not seed the guard row");
    }

    private Block unconfirmedBeaconEmbedding(AttestationData att) throws Exception {
        Block beacon = Block.createBlock(params, genesis, genesis);
        beacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(1L);
        ri.setPrevRewardHash(genesis.getHash());
        ri.setBlocks(new HashSet<>());
        Transaction rewardTx = new Transaction(params);
        rewardTx.setData(ri.toByteArray());
        beacon.addTransaction(rewardTx);
        SlotData sd = new SlotData(params.getSlotsPerEpoch(), 1L, 0L, genesis.getHash());
        sd.setAttestations(new ArrayList<>(List.of(att)));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        beacon.addTransaction(SlotDataCodec.toTransaction(params, sd));
        store.put(beacon);
        return beacon;
    }

    private AttestationData vote(PQKey key, long sourceEpoch, long targetEpoch,
            String head) {
        AttestationData a = new AttestationData();
        long slot = AttestationData.assignedSlot(key.getPubKey(), targetEpoch,
                params.getSlotsPerEpoch());
        a.setSlot(slot);
        a.setEpoch(targetEpoch);
        a.setSourceEpoch(sourceEpoch);
        a.setTargetEpoch(targetEpoch);
        a.setSourceCheckpoint(Sha256Hash.of(("source-" + sourceEpoch).getBytes(StandardCharsets.UTF_8)));
        a.setTargetCheckpoint(Sha256Hash.of(("target-" + targetEpoch).getBytes(StandardCharsets.UTF_8)));
        a.setBeaconBlockHash(Sha256Hash.of(head.getBytes(StandardCharsets.UTF_8)));
        a.setValidatorPubkey(key.getPubKey());
        return a;
    }
}
