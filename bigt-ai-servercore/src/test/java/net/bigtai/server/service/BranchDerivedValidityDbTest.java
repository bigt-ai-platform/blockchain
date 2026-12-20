package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Token;
import net.bigtai.core.TokenInfo;
import net.bigtai.core.TokenType;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockInvalidException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * F-1/F-2/F-3 regressions: validity is a function of the candidate block's
 * parent ancestry, never node-local apply/confirmation progress.
 *
 * <ul>
 *   <li>F-1: the existing STAKE generation (slashed/exited state, credentials,
 *       commitment) comes from the branch, not the local stake row.</li>
 *   <li>F-2: EXIT nonce replay is checked against confirmed EXITs on the
 *       candidate's branch, not a global node ledger.</li>
 *   <li>F-3: TOKEN/DOMAIN issuance replay is checked against confirmed
 *       issuers on the candidate's branch, not local confirmation indexes.</li>
 * </ul>
 */
public class BranchDerivedValidityDbTest {

    private static final String DB = "bigtangle_branch_validity_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;
    private final java.util.List<PostgreSQLFullBlockStore> secondaryStores = new java.util.ArrayList<>();
    private StakeService stakeService;
    private Block genesis;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + DB);
            s.execute("CREATE DATABASE " + DB);
        } finally {
            try {
                maintenance.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        params = new TestParams();
        params.setSlotsPerEpoch(32L);
        CasperService.useAttestationPolicy(params);
        genesis = UtilGeneseBlock.createGenesis(params);
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        stakeService = new StakeService();
        set(stakeService, "networkParameters", params);
        set(stakeService, "serverConfiguration", null);
        bootstrap();
    }

    @AfterEach
    public void tearDown() throws Exception {
        for (PostgreSQLFullBlockStore secondary : secondaryStores) {
            try {
                secondary.close();
            } catch (Exception ignore) {
                // best effort
            }
        }
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void stakeVerifierAndApplyUseBranchGenerationNotStaleLocalRow() throws Exception {
        PQKey validator = PQKey.createNew();
        net.bigtai.core.ValidatorPubkeyIndex.register(validator.getPubKey());
        byte[] branchCreds = validator.getPubKeyHash();
        byte[] branchCommitment = RandaoService.proposerCommitment(validator);
        PQKey other = PQKey.createNew();
        byte[] otherCreds = other.getPubKeyHash();
        byte[] otherCommitment = RandaoService.proposerCommitment(other);

        Block original = validStakeBlock(genesis, validator, branchCreds, branchCommitment, "orig");
        putStored(original, 1L, false);
        long parentChainlength = 2L * params.getSlotsPerEpoch();
        Block parent = beacon(genesis, genesis.getHash(), parentChainlength,
                Set.of(original.getHash()));
        putBeacon(parent, genesis.getHash(), parentChainlength);
        BranchFactTestSupport.recordConfirmed(parent, List.of(original), store);

        // Node-local divergence: this node never applied the branch's stake
        // and still holds a slashed sibling row with different credentials.
        StakeRecord stale = new StakeRecord(validator.getPubKey(), StakeService.MIN_STAKE,
                otherCreds);
        stale.setBlockHash(Sha256Hash.of("sibling-stake".getBytes(StandardCharsets.UTF_8)));
        stale.setTxHash(Sha256Hash.of("sibling-stake-tx".getBytes(StandardCharsets.UTF_8)));
        stale.setActivatedEpoch(0L);
        stale.setSlashed(true);
        stale.setRandaoCommitment(otherCommitment);
        store.saveStakeDeposit(stale);

        StakeRecord derived = StakeService.stakeGenerationOnBranch(validator.getPubKey(),
                parent.getHash(), store);
        assertNotNull(derived, "the branch generation must be derived from ancestry");
        assertFalse(derived.isSlashed(),
                "a local slashed flag from another branch must not taint the branch generation");
        assertTrue(java.util.Arrays.equals(branchCreds, derived.getWithdrawalCredentials()),
                "the branch generation's withdrawal credentials come from the branch STAKE block");
        assertTrue(java.util.Arrays.equals(branchCommitment, derived.getRandaoCommitment()),
                "the branch generation carries its RANDAO commitment");

        Block wrongCreds = validStakeBlock(parent, validator, otherCreds, branchCommitment,
                "wrong-creds");
        BlockInvalidException credsRejected = assertThrows(BlockInvalidException.class,
                () -> invokeStakeCheck(wrongCreds, store));
        assertTrue(credsRejected.getMessage().contains("withdrawal credentials"),
                "a top-up changing the branch credentials must be rejected: " + credsRejected);

        Block wrongCommitment = validStakeBlock(parent, validator, branchCreds, otherCommitment,
                "wrong-commitment");
        BlockInvalidException commitRejected = assertThrows(BlockInvalidException.class,
                () -> invokeStakeCheck(wrongCommitment, store));
        assertTrue(commitRejected.getMessage().contains("RANDAO"),
                "a top-up changing the branch commitment must be rejected: " + commitRejected);

        Block goodTopUp = validStakeBlock(parent, validator, branchCreds, branchCommitment,
                "good-top-up");
        SolidityState state = invokeStakeCheck(goodTopUp, store);
        assertEquals(SolidityState.State.Success, state.getState(),
                "the verifier must accept the branch-consistent top-up despite the stale local row");

        boolean changed = stakeService.applyStakeBlockChanged(goodTopUp, store, -1L, null);
        assertTrue(changed, "the apply path must accept the branch-consistent top-up");
        StakeRecord applied = store.getStakeDeposit(validator.getPubKey());
        assertEquals(StakeService.MIN_STAKE.add(StakeService.MIN_STAKE), applied.getAmount(),
                "apply must accumulate against the branch generation amount");
    }

    @Test
    public void stakeTopUpVerdictsAndRowsMatchAcrossAppliedAndFoldOnlyStores() throws Exception {
        PostgreSQLFullBlockStore peer = openSecondaryStore("stake_peer");
        PQKey validator = PQKey.createNew();
        net.bigtai.core.ValidatorPubkeyIndex.register(validator.getPubKey());
        byte[] creds = validator.getPubKeyHash();
        byte[] commitment = RandaoService.proposerCommitment(validator);
        PQKey other = PQKey.createNew();
        byte[] otherCreds = other.getPubKeyHash();
        byte[] otherCommitment = RandaoService.proposerCommitment(other);

        Block original = validStakeBlock(genesis, validator, creds, commitment, "orig2");
        long parentChainlength = 2L * params.getSlotsPerEpoch();
        Block parent = beacon(genesis, genesis.getHash(), parentChainlength,
                Set.of(original.getHash()));
        for (PostgreSQLFullBlockStore target : List.of(store, peer)) {
            putStored(target, original, 1L, false);
            putBeacon(target, parent, genesis.getHash(), parentChainlength);
            BranchFactTestSupport.recordConfirmed(parent, List.of(original), target);
        }
        // One node applied the prior STAKE; the fold-only node has no local row.
        assertTrue(stakeService.applyStakeBlockChanged(original, store, 0L, parent),
                "precondition: the applied node records the prior STAKE");
        assertNotNull(store.getStakeDeposit(validator.getPubKey()));
        assertNull(peer.getStakeDeposit(validator.getPubKey()),
                "precondition: the fold-only node has no local stake row");

        Block wrongCreds = validStakeBlock(parent, validator, otherCreds, commitment, "wrong-creds2");
        Block wrongCommitment = validStakeBlock(parent, validator, creds, otherCommitment,
                "wrong-commitment2");
        Block goodTopUp = validStakeBlock(parent, validator, creds, commitment, "good-top-up2");
        for (PostgreSQLFullBlockStore target : List.of(store, peer)) {
            BlockInvalidException credsRejected = assertThrows(BlockInvalidException.class,
                    () -> invokeStakeCheck(wrongCreds, target));
            assertTrue(credsRejected.getMessage().contains("withdrawal credentials"));
            BlockInvalidException commitRejected = assertThrows(BlockInvalidException.class,
                    () -> invokeStakeCheck(wrongCommitment, target));
            assertTrue(commitRejected.getMessage().contains("RANDAO"));
            assertEquals(SolidityState.State.Success,
                    invokeStakeCheck(goodTopUp, target).getState(),
                    "both applied and fold-only nodes must accept the branch-consistent top-up");
        }

        // Confirm the top-up on both nodes and compare the resulting rows.
        Block confirm = beacon(parent, parent.getHash(), 3L * params.getSlotsPerEpoch(),
                Set.of(goodTopUp.getHash()));
        for (PostgreSQLFullBlockStore target : List.of(store, peer)) {
            putBeacon(target, confirm, parent.getHash(), 3L * params.getSlotsPerEpoch());
            BranchFactTestSupport.recordConfirmed(confirm, List.of(goodTopUp), target);
        }
        assertTrue(stakeService.applyStakeBlockChanged(original, peer, 0L, parent),
                "the fold-only node applies the original when it confirms");
        for (PostgreSQLFullBlockStore target : List.of(store, peer)) {
            assertTrue(stakeService.applyStakeBlockChanged(goodTopUp, target, 1L, confirm),
                    "both nodes apply the same confirmed top-up");
        }
        StakeRecord appliedStore = store.getStakeDeposit(validator.getPubKey());
        StakeRecord appliedPeer = peer.getStakeDeposit(validator.getPubKey());
        assertEquals(StakeService.MIN_STAKE.add(StakeService.MIN_STAKE), appliedStore.getAmount());
        assertEquals(appliedStore.getAmount(), appliedPeer.getAmount(),
                "applied and fold-only nodes end with the same aggregate stake");
        assertEquals(appliedStore.getBlockHash(), appliedPeer.getBlockHash());
        assertEquals(appliedStore.getTxHash(), appliedPeer.getTxHash());
        assertTrue(java.util.Arrays.equals(appliedStore.getWithdrawalCredentials(),
                appliedPeer.getWithdrawalCredentials()));
        List<net.bigtai.core.StakeBond> bondsStore = store.getStakeBonds(validator.getPubKey());
        List<net.bigtai.core.StakeBond> bondsPeer = peer.getStakeBonds(validator.getPubKey());
        assertEquals(bondSignature(bondsStore), bondSignature(bondsPeer),
                "applied and fold-only nodes end with the same bond rows");

        // An exited generation's top-up is rejected identically on both nodes.
        PQKey exited = PQKey.createNew();
        net.bigtai.core.ValidatorPubkeyIndex.register(exited.getPubKey());
        byte[] exitedCreds = exited.getPubKeyHash();
        byte[] exitedCommit = RandaoService.proposerCommitment(exited);
        Block exitStake = validStakeBlock(genesis, exited, exitedCreds, exitedCommit, "exit-stake");
        Block exitParent = beacon(genesis, genesis.getHash(), 2L * params.getSlotsPerEpoch(),
                Set.of(exitStake.getHash()));
        Block exit = exitBlock(exitParent, Utils.HEX.encode(exited.getPubKey()), 7L, "exit7");
        Block exitConfirm = beacon(exitParent, exitParent.getHash(), 3L * params.getSlotsPerEpoch(),
                Set.of(exit.getHash()));
        for (PostgreSQLFullBlockStore target : List.of(store, peer)) {
            putStored(target, exitStake, 1L, false);
            putBeacon(target, exitParent, genesis.getHash(), 2L * params.getSlotsPerEpoch());
            BranchFactTestSupport.recordConfirmed(exitParent, List.of(exitStake), target);
            putStored(target, exit, 2L, false);
            putBeacon(target, exitConfirm, exitParent.getHash(), 3L * params.getSlotsPerEpoch());
            BranchFactTestSupport.recordConfirmed(exitConfirm, List.of(exit), target);
        }
        assertTrue(stakeService.applyStakeBlockChanged(exitStake, store, 0L, exitParent));
        stakeService.applyExitBlock(exit, store);
        Block exitedTopUp = validStakeBlock(exitConfirm, exited, exitedCreds, exitedCommit,
                "exited-topup");
        for (PostgreSQLFullBlockStore target : List.of(store, peer)) {
            BlockInvalidException rejected = assertThrows(BlockInvalidException.class,
                    () -> invokeStakeCheck(exitedTopUp, target));
            assertTrue(rejected.getMessage().contains("retired"),
                    "the exited-key top-up must be rejected from branch state: " + rejected);
        }
        // The same top-up using an OLDER parent (before the exit confirmation)
        // must also be rejected when the confirming branch anchor is known:
        // validating against the candidate's own parent let a stale-parent
        // block confirm with no effect while apply used the confirming branch.
        Block staleParentTopUp = validStakeBlock(exitParent, exited, exitedCreds, exitedCommit,
                "stale-parent-topup");
        for (PostgreSQLFullBlockStore target : List.of(store, peer)) {
            BlockInvalidException rejected = assertThrows(BlockInvalidException.class,
                    () -> invokeStakeCheck(staleParentTopUp, exitConfirm.getHash(), target),
                    "an old-parent top-up must be judged against the confirming branch");
            assertTrue(rejected.getMessage().contains("retired"),
                    "the rejection must be the branch lifecycle rule: " + rejected);
        }
    }

    @Test
    public void readableBranchWithoutLifecycleEventsDoesNotLeakLocalStakeRow() throws Exception {
        PostgreSQLFullBlockStore peer = openSecondaryStore("empty_branch_peer");
        PQKey validator = PQKey.createNew();
        net.bigtai.core.ValidatorPubkeyIndex.register(validator.getPubKey());
        byte[] branchCreds = validator.getPubKeyHash();
        byte[] branchCommitment = RandaoService.proposerCommitment(validator);
        PQKey siblingKey = PQKey.createNew();
        byte[] siblingCreds = siblingKey.getPubKeyHash();
        byte[] siblingCommitment = RandaoService.proposerCommitment(siblingKey);

        long chainlength = 2L * params.getSlotsPerEpoch();
        Block sharedParent = beacon(genesis, genesis.getHash(), chainlength, Set.of());
        for (PostgreSQLFullBlockStore target : List.of(store, peer)) {
            putBeacon(target, sharedParent, genesis.getHash(), chainlength);
            BranchFactTestSupport.recordConfirmed(sharedParent, List.of(), target);
        }

        // One node applied a STAKE for this key on a SIBLING branch; the shared
        // branch itself has no STAKE/EXIT/SLASHING lifecycle events at all.
        StakeRecord siblingRow = new StakeRecord(validator.getPubKey(),
                StakeService.MIN_STAKE, siblingCreds);
        siblingRow.setBlockHash(Sha256Hash.of("sibling-branch-stake".getBytes(StandardCharsets.UTF_8)));
        siblingRow.setTxHash(Sha256Hash.of("sibling-branch-tx".getBytes(StandardCharsets.UTF_8)));
        siblingRow.setActivatedEpoch(0L);
        siblingRow.setSlashed(true);
        siblingRow.setRandaoCommitment(siblingCommitment);
        store.saveStakeDeposit(siblingRow);
        assertNotNull(store.getStakeDeposit(validator.getPubKey()),
                "precondition: the applied node holds the sibling branch row");
        assertNull(peer.getStakeDeposit(validator.getPubKey()),
                "precondition: the fold-only node has no local stake row");

        for (PostgreSQLFullBlockStore target : List.of(store, peer)) {
            assertNull(StakeService.stakeGenerationOnBranch(validator.getPubKey(),
                            sharedParent.getHash(), target),
                    "an otherwise readable branch with no lifecycle events must derive null, "
                            + "not use a node-local sibling row");
        }

        Block candidate = validStakeBlock(sharedParent, validator, branchCreds, branchCommitment,
                "empty-branch-stake");
        for (PostgreSQLFullBlockStore target : List.of(store, peer)) {
            assertEquals(SolidityState.State.Success, invokeStakeCheck(candidate, target).getState(),
                    "both nodes must agree a first STAKE on the empty shared branch is valid");
        }
    }

    /**
     * F-1/F-3 on a real {@code BLOCKTYPE_INITIAL} genesis parent. The genesis
     * is not a legacy fixture: a sibling genesis child's local stake row or
     * confirmed token/domain index describes that sibling branch only and must
     * not decide validity for a candidate sharing the genesis parent.
     */
    @Test
    public void genesisParentSiblingLocalRowsDoNotDetermineValidity() throws Exception {
        PostgreSQLFullBlockStore foldOnly = openSecondaryStore("genesis_parent_peer");

        // --- STAKE parented directly on genesis -----------------------------
        PQKey validator = PQKey.createNew();
        net.bigtai.core.ValidatorPubkeyIndex.register(validator.getPubKey());
        byte[] branchCreds = validator.getPubKeyHash();
        byte[] branchCommitment = RandaoService.proposerCommitment(validator);
        PQKey siblingKey = PQKey.createNew();
        byte[] siblingCreds = siblingKey.getPubKeyHash();
        byte[] siblingCommitment = RandaoService.proposerCommitment(siblingKey);
        StakeRecord siblingRow = new StakeRecord(validator.getPubKey(),
                StakeService.MIN_STAKE, siblingCreds);
        siblingRow.setBlockHash(Sha256Hash.of("sibling-genesis-stake".getBytes(StandardCharsets.UTF_8)));
        siblingRow.setTxHash(Sha256Hash.of("sibling-genesis-stake-tx".getBytes(StandardCharsets.UTF_8)));
        siblingRow.setActivatedEpoch(0L);
        siblingRow.setSlashed(true);
        siblingRow.setRandaoCommitment(siblingCommitment);
        store.saveStakeDeposit(siblingRow);
        assertNotNull(store.getStakeDeposit(validator.getPubKey()),
                "precondition: the applied node holds a sibling genesis child's stake row");
        assertNull(foldOnly.getStakeDeposit(validator.getPubKey()),
                "precondition: the fold-only node has no local stake row");

        for (PostgreSQLFullBlockStore target : List.of(store, foldOnly)) {
            assertNull(StakeService.stakeGenerationOnBranch(validator.getPubKey(),
                            genesis.getHash(), target),
                    "a real genesis parent has no lifecycle evidence and must derive null; "
                            + "a sibling local row is not branch state");
        }
        Block stakeCandidate = validStakeBlock(genesis, validator, branchCreds,
                branchCommitment, "genesis-parent-stake");
        for (PostgreSQLFullBlockStore target : List.of(store, foldOnly)) {
            assertEquals(SolidityState.State.Success,
                    invokeStakeCheck(stakeCandidate, target).getState(),
                    "applied and fold-only nodes must both accept a first STAKE on genesis "
                            + "despite a slashed sibling local row with different credentials");
        }

        // --- TOKEN_CREATION parented directly on genesis --------------------
        String tokenId = "beef1234";
        Block siblingToken = tokenCreationBlock(genesis, tokenId, 0L, "SiblingToken", false,
                "domain-prev", "sibling-genesis-token");
        putStored(store, siblingToken, 1L, false);
        store.insertToken(siblingToken.getHash(), true, tokenId, 0L, BigInteger.valueOf(1_000),
                "SiblingToken", null, null, 1, TokenType.token.ordinal(), false,
                siblingToken.getHash(), null, false, null, null, 0, "domain-prev");
        assertNotNull(store.getTokenIssuingConfirmedBlock(tokenId, 0L),
                "precondition: the applied node holds a sibling local token index");
        assertNull(foldOnly.getTokenIssuingConfirmedBlock(tokenId, 0L),
                "precondition: the fold-only node has no local token index");
        Block tokenCandidate = tokenCreationBlock(genesis, tokenId, 0L, "SiblingToken", false,
                "domain-prev", "candidate-genesis-token");
        for (PostgreSQLFullBlockStore target : List.of(store, foldOnly)) {
            assertFalse(ServiceBaseCheck.tokenIssuanceReplay(tokenCandidate, target, tokenId, 0L),
                    "a local confirmed token row from a sibling genesis child must not reject "
                            + "a valid issuance on the shared genesis ancestry");
        }

        // --- DOMAIN identity parented directly on genesis -------------------
        String domainTokenId = "cafe0002";
        Block siblingDomain = tokenCreationBlock(genesis, domainTokenId, 0L, "example", true,
                "domain-pred", "sibling-genesis-domain");
        putStored(store, siblingDomain, 1L, false);
        store.insertToken(siblingDomain.getHash(), true, domainTokenId, 0L, BigInteger.TEN,
                "example", null, "example", 1, TokenType.domainname.ordinal(), false,
                siblingDomain.getHash(), null, false, null, null, 0, "domain-pred");
        assertNotNull(store.getDomainIssuingConfirmedBlock("example", "domain-pred", 0L),
                "precondition: the applied node holds a sibling local domain index");
        assertNull(foldOnly.getDomainIssuingConfirmedBlock("example", "domain-pred", 0L),
                "precondition: the fold-only node has no local domain index");
        Block domainCandidate = tokenCreationBlock(genesis, "cafe0003", 0L, "example", true,
                "domain-pred", "candidate-genesis-domain");
        for (PostgreSQLFullBlockStore target : List.of(store, foldOnly)) {
            assertFalse(ServiceBaseCheck.domainIssuanceReplay(domainCandidate, target, "example",
                    "domain-pred", 0L),
                    "a local confirmed domain row from a sibling genesis child must not reject "
                            + "a valid domain issuance on the shared genesis ancestry");
        }
    }

    @Test
    public void releasedFinalizedExitedKeyReStakePassesValidationAndApply() throws Exception {
        long S = params.getSlotsPerEpoch();
        PQKey voter = PQKey.createNew();
        PQKey offender = PQKey.createNew();
        PQKey freshCredsKey = PQKey.createNew();
        net.bigtai.core.ValidatorPubkeyIndex.register(voter.getPubKey());
        net.bigtai.core.ValidatorPubkeyIndex.register(offender.getPubKey());
        byte[] voterCreds = voter.getPubKeyHash();
        byte[] voterCommitment = RandaoService.proposerCommitment(voter);
        byte[] oldCreds = offender.getPubKeyHash();
        byte[] oldCommitment = RandaoService.proposerCommitment(offender);
        byte[] newCreds = freshCredsKey.getPubKeyHash();
        byte[] newCommitment = RandaoService.proposerCommitment(freshCredsKey);

        Block voterStake = validStakeBlock(genesis, voter, voterCreds, voterCommitment,
                "release-voter");
        Block offenderStake = validStakeBlock(genesis, offender, oldCreds, oldCommitment,
                "release-offender-stake");
        Block offenderExit = exitBlock(genesis, Utils.HEX.encode(offender.getPubKey()), 11L,
                "release-exit");
        putStored(voterStake, 1L, false);
        putStored(offenderStake, 2L, false);
        putStored(offenderExit, 3L, false);

        Block b0 = beacon(genesis, genesis.getHash(), 1L, Set.of(voterStake.getHash()));
        putBeacon(b0, genesis.getHash(), 1L);
        BranchFactTestSupport.recordConfirmed(b0, List.of(voterStake), store);

        long eventChainlength = 4L * S;
        Block b1 = beacon(b0, b0.getHash(), eventChainlength,
                Set.of(offenderStake.getHash(), offenderExit.getHash()));
        putBeacon(b1, b0.getHash(), eventChainlength);
        BranchFactTestSupport.recordConfirmed(b1, List.of(offenderStake, offenderExit), store);

        StakeRecord exited = StakeService.stakeGenerationOnBranch(offender.getPubKey(),
                b1.getHash(), store);
        assertNotNull(exited, "precondition: the branch has the exited generation");
        assertTrue(exited.isExiting());
        assertFalse(exited.isSlashed());
        assertFalse(StakeService.stakeResteakAcceptedOnBranch(offender.getPubKey(),
                        b1.getHash(), store),
                "precondition: an unreleased exit cannot be replaced by a re-stake");

        long expectedRelease = (eventChainlength - 1L) / S
                + StakeService.withdrawalDelayEpochs(S);
        long finalityChainlength = (expectedRelease + 2L) * S;
        List<AttestationData> votes = new ArrayList<>();
        votes.add(vote(voter, expectedRelease, 0L, genesis.getHash(), b1.getHash()));
        votes.add(vote(voter, expectedRelease + 1L, expectedRelease, b1.getHash(), b1.getHash()));
        Block b2 = beaconWithVotes(b1, b1.getHash(), finalityChainlength, List.of(), votes, 91);
        putBeacon(b2, b1.getHash(), finalityChainlength);
        BranchFactTestSupport.recordConfirmed(b2, List.of(), store);

        assertTrue(StakeService.stakeResteakAcceptedOnBranch(offender.getPubKey(),
                        b2.getHash(), store),
                "the exited generation's withdrawal release epoch must be finalized on the branch");

        Block restake = validStakeBlock(b2, offender, newCreds, newCommitment,
                "released-restake");
        assertEquals(SolidityState.State.Success, invokeStakeCheck(restake, store).getState(),
                "validation must accept the re-stake once the exited release epoch is finalized");

        Block confirm = beacon(b2, b2.getHash(), finalityChainlength + 1L,
                Set.of(restake.getHash()));
        putBeacon(confirm, b2.getHash(), finalityChainlength + 1L);
        BranchFactTestSupport.recordConfirmed(confirm, List.of(restake), store);
        assertTrue(stakeService.applyStakeBlockChanged(restake, store, 10L, confirm),
                "apply must accept the same branch-accepted re-stake");
        StakeRecord applied = store.getStakeDeposit(offender.getPubKey());
        assertNotNull(applied, "the re-stake must produce a fresh generation row");
        assertEquals(restake.getHash(), applied.getBlockHash(),
                "the new generation identity is the re-stake block");
        assertEquals(StakeService.MIN_STAKE, applied.getAmount());
        assertTrue(java.util.Arrays.equals(newCreds, applied.getWithdrawalCredentials()),
                "an accepted re-stake is a new generation and may set fresh credentials");
    }

    private static List<String> bondSignature(List<net.bigtai.core.StakeBond> bonds) {
        List<String> out = new ArrayList<>();
        if (bonds != null) {
            for (net.bigtai.core.StakeBond b : bonds) {
                if (b == null) {
                    continue;
                }
                out.add(b.getBlockHash() + ":" + b.getTxHash() + ":" + b.getOutputIndex()
                        + ":" + b.getAmount() + ":" + b.getBurnedBy());
            }
        }
        java.util.Collections.sort(out);
        return out;
    }

    @Test
    public void exitNonceReplayUsesCandidateBranchNotGlobalLedger() throws Exception {
        PostgreSQLFullBlockStore peer = openSecondaryStore("exit_peer");
        PQKey validator = PQKey.createNew();
        String pubkeyHex = Utils.HEX.encode(validator.getPubKey());
        long nonce = 42L;
        // Two competing fork EXIT blocks with the same signed nonce. Both are
        // valid against their shared parent (genesis), on either node.
        Block forkA = exitBlock(genesis, pubkeyHex, nonce, "fork-a");
        Block forkB = exitBlock(genesis, pubkeyHex, nonce, "fork-b");
        for (PostgreSQLFullBlockStore target : List.of(store, peer)) {
            putStored(target, forkA, 2L, false);
            putStored(target, forkB, 2L, false);
            assertFalse(StakeService.exitNonceUsedOnBranch(forkA, pubkeyHex, nonce, target),
                    "a fork EXIT is valid on its shared parent ancestry");
            assertFalse(StakeService.exitNonceUsedOnBranch(forkB, pubkeyHex, nonce, target),
                    "the competing fork EXIT is valid on its shared parent ancestry");
        }

        long parentChainlength = 2L * params.getSlotsPerEpoch();
        Block parentA = beacon(genesis, genesis.getHash(), parentChainlength,
                Set.of(forkA.getHash()));
        putBeacon(store, parentA, genesis.getHash(), parentChainlength);
        BranchFactTestSupport.recordConfirmed(parentA, List.of(forkA), store);
        store.savePosState(StakeService.EXIT_NONCE_SERVICE, pubkeyHex + ":" + nonce,
                forkA.getHash().getBytes());

        Block parentB = beacon(genesis, genesis.getHash(), parentChainlength + 1L,
                Set.of(forkB.getHash()));
        putBeacon(peer, parentB, genesis.getHash(), parentChainlength + 1L);
        BranchFactTestSupport.recordConfirmed(parentB, List.of(forkB), peer);
        peer.savePosState(StakeService.EXIT_NONCE_SERVICE, pubkeyHex + ":" + nonce,
                forkB.getHash().getBytes());

        // Re-validating the applying block itself stays idempotent.
        assertFalse(StakeService.exitNonceUsedOnBranch(forkA, pubkeyHex, nonce, store));
        assertFalse(StakeService.exitNonceUsedOnBranch(forkB, pubkeyHex, nonce, peer));
        // The competing fork's block is still valid on the other branch.
        assertFalse(StakeService.exitNonceUsedOnBranch(forkB, pubkeyHex, nonce, store));
        assertFalse(StakeService.exitNonceUsedOnBranch(forkA, pubkeyHex, nonce, peer));

        // A different block reusing the nonce on the same branch is rejected.
        Block replayA = exitBlock(parentA, pubkeyHex, nonce, "replay-a");
        Block replayB = exitBlock(parentB, pubkeyHex, nonce, "replay-b");
        assertTrue(StakeService.exitNonceUsedOnBranch(replayA, pubkeyHex, nonce, store));
        assertTrue(StakeService.exitNonceUsedOnBranch(replayB, pubkeyHex, nonce, peer));
        // A replay may carry an older parent that predates the confirmed EXIT.
        // When the confirming branch anchor is supplied, uniqueness must still
        // see the confirmed EXIT on that branch; anchoring only at the
        // candidate's chosen parent bypassed the rule.
        Block oldParentReplayA = exitBlock(genesis, pubkeyHex, nonce, "replay-old-parent-a");
        Block oldParentReplayB = exitBlock(genesis, pubkeyHex, nonce, "replay-old-parent-b");
        assertFalse(StakeService.exitNonceUsedOnBranch(oldParentReplayA, pubkeyHex, nonce, store),
                "precondition: the old candidate parent's ancestry has no confirmed EXIT");
        assertTrue(StakeService.exitNonceUsedOnBranch(oldParentReplayA, parentA.getHash(),
                pubkeyHex, nonce, store),
                "the confirming branch anchor must reject the old-parent replay");
        assertTrue(StakeService.exitNonceUsedOnBranch(oldParentReplayB, parentB.getHash(),
                pubkeyHex, nonce, peer),
                "the confirming branch anchor must reject the old-parent replay");

        // Missing ancestry defers (retryable), never returns a verdict.
        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> StakeService.exitNonceUsedOnBranch(replayA, pubkeyHex, nonce, peer));

        // Reorg onto the longer branch: the stale local ledger row from branch
        // A must not veto a new EXIT on branch B, while branch B's own replay
        // evidence still applies.
        putBeacon(store, parentB, genesis.getHash(), parentChainlength + 1L);
        BranchFactTestSupport.recordConfirmed(parentB, List.of(forkB), store);
        Block freshOnLonger = exitBlock(parentB, pubkeyHex, nonce + 1L, "fresh-longer");
        assertFalse(StakeService.exitNonceUsedOnBranch(freshOnLonger, pubkeyHex, nonce + 1L,
                store), "reorging onto the longer branch accepts a fresh exit");
        assertTrue(StakeService.exitNonceUsedOnBranch(replayB, pubkeyHex, nonce, store),
                "the longer branch's own confirmed EXIT still rejects a same-branch replay");

        // A stale global ledger row from a sibling branch must not veto this branch.
        long siblingNonce = 77L;
        Sha256Hash siblingBlock = Sha256Hash.of("sibling-exit".getBytes(StandardCharsets.UTF_8));
        store.savePosState(StakeService.EXIT_NONCE_SERVICE, pubkeyHex + ":" + siblingNonce,
                siblingBlock.getBytes());
        Block candidateSiblingNonce = exitBlock(parentA, pubkeyHex, siblingNonce,
                "branch-exit-77");
        assertTrue(StakeService.exitNonceAlreadyUsed(store, pubkeyHex, siblingNonce,
                candidateSiblingNonce.getHash()),
                "precondition: the old global ledger rejects the sibling nonce");
        assertFalse(StakeService.exitNonceUsedOnBranch(candidateSiblingNonce, pubkeyHex,
                siblingNonce, store),
                "a sibling branch's applied nonce must not reject a valid EXIT on this branch");

        // Removing the local ledger must not let a branch replay through.
        store.deletePosState(StakeService.EXIT_NONCE_SERVICE, pubkeyHex + ":" + nonce);
        assertTrue(StakeService.exitNonceUsedOnBranch(replayA, pubkeyHex, nonce, store),
                "branch facts still prove the replay when the local ledger is absent");
    }

    @Test
    public void tokenAndDomainReplayUseCandidateBranchNotLocalIndexes() throws Exception {
        PostgreSQLFullBlockStore peer = openSecondaryStore("issuance_peer");

        // --- Token identity -------------------------------------------------
        String tokenId = "ab12cd34";
        Block issuer = tokenCreationBlock(genesis, tokenId, 1L, "ReplayToken", false,
                "domain-prev", "issuer");
        long parentChainlength = 2L * params.getSlotsPerEpoch();
        Block parent = beacon(genesis, genesis.getHash(), parentChainlength,
                Set.of(issuer.getHash()));
        for (PostgreSQLFullBlockStore target : List.of(store, peer)) {
            putStored(target, issuer, 1L, false);
            putBeacon(target, parent, genesis.getHash(), parentChainlength);
            BranchFactTestSupport.recordConfirmed(parent, List.of(issuer), target);
        }
        assertNull(store.getTokenIssuingConfirmedBlock(tokenId, 1L),
                "precondition: the fold-only node never inserted the issuer locally");
        assertNull(peer.getTokenIssuingConfirmedBlock(tokenId, 1L));
        // The other node has the local confirmed token row (different apply /
        // confirmation progress) and must still agree from branch evidence.
        peer.insertToken(issuer.getHash(), true, tokenId, 1L, BigInteger.valueOf(1_000),
                "ReplayToken", null, null, 1, TokenType.token.ordinal(), false,
                issuer.getHash(), null, false, null, null, 0, "domain-prev");
        assertNotNull(peer.getTokenIssuingConfirmedBlock(tokenId, 1L));

        Block tokenReplay = tokenCreationBlock(parent, tokenId, 1L, "ReplayToken", false,
                "domain-prev", "token-replay");
        for (PostgreSQLFullBlockStore target : List.of(store, peer)) {
            assertTrue(ServiceBaseCheck.tokenIssuanceReplay(tokenReplay, target, tokenId, 1L),
                    "both stores reject the branch replay regardless of local token rows");
        }

        // A local confirmed row from a sibling branch must not reject a valid
        // issuance on this branch.
        String siblingTokenId = "deadbeef";
        Block siblingIssuer = tokenCreationBlock(genesis, siblingTokenId, 1L, "SiblingToken",
                false, "domain-prev", "sibling-issuer");
        putStored(siblingIssuer, 1L, false);
        store.insertToken(siblingIssuer.getHash(), true, siblingTokenId, 1L,
                BigInteger.valueOf(1_000), "SiblingToken", null, null, 1, TokenType.token.ordinal(),
                false, siblingIssuer.getHash(), null, false, null, null, 0, "domain-prev");
        assertNotNull(store.getTokenIssuingConfirmedBlock(siblingTokenId, 1L),
                "precondition: the local index resolves the sibling issuer");

        Block validToken = tokenCreationBlock(parent, siblingTokenId, 1L, "SiblingToken", false,
                "domain-prev", "sibling-replay");
        for (PostgreSQLFullBlockStore target : List.of(store, peer)) {
            assertFalse(ServiceBaseCheck.tokenIssuanceReplay(validToken, target, siblingTokenId,
                    1L), "a stale local index from another branch must not reject this branch");
        }

        // --- Domain identity ------------------------------------------------
        long domainChainlength = 6L * params.getSlotsPerEpoch();
        Block domainIssuer = tokenCreationBlock(genesis, "abcd1234", 0L, "example", true,
                "domain-pred", "domain-issuer");
        Block domainParent = beacon(genesis, genesis.getHash(), domainChainlength,
                Set.of(domainIssuer.getHash()));
        for (PostgreSQLFullBlockStore target : List.of(store, peer)) {
            putStored(target, domainIssuer, 1L, false);
            putBeacon(target, domainParent, genesis.getHash(), domainChainlength);
            BranchFactTestSupport.recordConfirmed(domainParent, List.of(domainIssuer), target);
        }
        peer.insertToken(domainIssuer.getHash(), true, "abcd1234", 0L, BigInteger.TEN,
                "example", null, "example", 1, TokenType.domainname.ordinal(), false,
                domainIssuer.getHash(), null, false, null, null, 0, "domain-pred");
        Block domainReplay = tokenCreationBlock(domainParent, "abcd1234", 0L, "example", true,
                "domain-pred", "domain-replay");
        for (PostgreSQLFullBlockStore target : List.of(store, peer)) {
            assertTrue(ServiceBaseCheck.domainIssuanceReplay(domainReplay, target, "example",
                    "domain-pred", 0L),
                    "both stores reject the branch domain replay regardless of local rows");
        }
        Block freshDomain = tokenCreationBlock(domainParent, "abcd9999", 0L, "fresh", true,
                "domain-pred", "fresh-domain");
        for (PostgreSQLFullBlockStore target : List.of(store, peer)) {
            assertFalse(ServiceBaseCheck.domainIssuanceReplay(freshDomain, target, "fresh",
                    "domain-pred", 0L), "a different domain identity is not a replay");
        }

        // A domain issuance is ALSO a token identity: reusing the same
        // (tokenid, index) with a different name/domain predecessor is a
        // replay even for a fold-only store that never inserted the original
        // token row into its local `tokens` table.
        Block domainTokenIdReplay = tokenCreationBlock(domainParent, "abcd1234", 0L,
                "different-name", true, "different-pred", "domain-tokenid-replay");
        for (PostgreSQLFullBlockStore target : List.of(store, peer)) {
            assertTrue(ServiceBaseCheck.tokenIssuanceReplay(domainTokenIdReplay, target,
                            "abcd1234", 0L),
                    "a domain token's (tokenid, index) identity must reject a replay on both "
                            + "fold-only and locally-confirmed stores");
        }
    }

    @Test
    public void missingAncestryDefersForAllBranchResolvers() throws Exception {
        Sha256Hash unknownParent = Sha256Hash.of("unknown-parent".getBytes(StandardCharsets.UTF_8));
        PQKey validator = PQKey.createNew();
        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> StakeService.stakeGenerationOnBranch(validator.getPubKey(), unknownParent,
                        store));
        Block exitCandidate = Block.setBlock7(params, unknownParent, unknownParent,
                BlockType.BLOCKTYPE_EXIT.name(), 0, 0);
        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> StakeService.exitNonceUsedOnBranch(exitCandidate, "ab".repeat(32), 1L,
                        store));
        Block tokenCandidate = Block.setBlock7(params, unknownParent, unknownParent,
                BlockType.BLOCKTYPE_TOKEN_CREATION.name(), 0, 0);
        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> ServiceBaseCheck.tokenIssuanceReplay(tokenCandidate, store, "ab12cd34", 0L));
        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> ServiceBaseCheck.domainIssuanceReplay(tokenCandidate, store, "example",
                        "domain-pred", 0L));
    }

    private AttestationData vote(PQKey key, long targetEpoch, long sourceEpoch,
            Sha256Hash sourceCheckpoint, Sha256Hash targetCheckpoint) {
        long slots = params.getSlotsPerEpoch();
        AttestationData a = new AttestationData();
        long slot = AttestationData.assignedSlot(key.getPubKey(), targetEpoch, slots);
        a.setSlot(slot);
        a.setEpoch(params.getEpochForSlot(slot));
        a.setSourceEpoch(sourceEpoch);
        a.setTargetEpoch(targetEpoch);
        a.setSourceCheckpoint(sourceCheckpoint);
        a.setTargetCheckpoint(targetCheckpoint);
        a.setBeaconBlockHash(Sha256Hash.of(("head-" + targetEpoch).getBytes()));
        a.setValidatorPubkey(key.getPubKey());
        AttestationSigner.sign(a, key, params);
        return a;
    }

    private Block beaconWithVotes(Block dagParent, Sha256Hash prevReward, long chainlength,
            List<Sha256Hash> refs, List<AttestationData> votes, int salt) throws Exception {
        long slots = params.getSlotsPerEpoch();
        Block b = Block.createBlock(params, dagParent, dagParent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setHeight(chainlength);
        b.setTime(1_700_000_000L + salt * 10_000L + chainlength);
        Transaction rtx = new Transaction(params);
        rtx.setData(new RewardInfo(prevReward, new HashSet<>(refs), chainlength).toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(chainlength, chainlength / slots, salt, dagParent.getHash());
        sd.setAttestations(new ArrayList<>(votes));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        b.invalidateTransactionHashes();
        return b;
    }

    // ---- fixture helpers ---------------------------------------------------

    private void bootstrap() throws Exception {
        bootstrapStore(store);
    }

    private void bootstrapStore(PostgreSQLFullBlockStore target) throws Exception {
        target.put(genesis);
        target.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
        target.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        target.updateBlockEvaluationSolid(genesis.getHash(), 2L);
        target.insertReward(genesis.getHash(), genesis.getHash(), 0L);
        target.updateRewardConfirmed(genesis.getHash(), true);
    }

    private PostgreSQLFullBlockStore openSecondaryStore(String suffix) throws Exception {
        String database = DB + "_" + suffix;
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + database + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + database);
            s.execute("CREATE DATABASE " + database);
        } finally {
            try {
                maintenance.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        PostgreSQLFullBlockStore secondary = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + database, USER, PASSWORD));
        secondary.create();
        bootstrapStore(secondary);
        secondaryStores.add(secondary);
        return secondary;
    }

    private void putStored(Block block, long chainlength, boolean confirmed) throws Exception {
        putStored(store, block, chainlength, confirmed);
    }

    private void putStored(PostgreSQLFullBlockStore target, Block block, long chainlength,
            boolean confirmed) throws Exception {
        target.put(block);
        target.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        target.updateBlockEvaluationConfirmed(block.getHash(), confirmed);
        target.updateBlockEvaluationSolid(block.getHash(), 0L);
    }

    private void putBeacon(Block beacon, Sha256Hash prevReward, long chainlength) throws Exception {
        putBeacon(store, beacon, prevReward, chainlength);
    }

    private void putBeacon(PostgreSQLFullBlockStore target, Block beacon, Sha256Hash prevReward,
            long chainlength) throws Exception {
        putStored(target, beacon, chainlength, false);
        target.insertReward(beacon.getHash(), prevReward, chainlength);
        target.updateRewardConfirmed(beacon.getHash(), false);
    }

    private Block beacon(Block parent, Sha256Hash prevReward, long chainlength,
            Set<Sha256Hash> refs) {
        return BranchFactTestSupport.beacon(params, parent, prevReward, chainlength, refs);
    }

    private Block validStakeBlock(Block parent, PQKey validator, byte[] creds, byte[] commitment,
            String tag) throws Exception {
        Block stake = Block.createBlock(params, parent, parent);
        stake.setBlockType(BlockType.BLOCKTYPE_STAKE);
        stake.setHeight(parent.getHeight() + 1L);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        Sha256Hash fundingBlock = Sha256Hash.of(("funding-block-" + tag).getBytes(StandardCharsets.UTF_8));
        Sha256Hash fundingTx = Sha256Hash.of(("funding-tx-" + tag).getBytes(StandardCharsets.UTF_8));
        byte[] proof = validator.sign(StakeService.stakeProofHash(creds, fundingBlock, fundingTx, 0L))
                .serialize();
        tx.setData(StakeService.buildStakeDepositData(validator.getPubKey(), creds, proof,
                commitment));
        tx.addInput(fundingBlock, fundingTx, 0L, new net.bigtai.script.Script(new byte[0]));
        tx.addOutput(new Coin(StakeService.MIN_STAKE, NetworkParameters.BIGT_AI_TOKENID), validator);
        stake.addTransaction(tx);
        stake.invalidateTransactionHashes();
        return stake;
    }

    private Block exitBlock(Block parent, String pubkeyHex, long nonce, String tag) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_EXIT);
        block.setHeight(parent.getHeight() + 1L);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        Map<String, Object> data = new HashMap<>();
        data.put("pubkey", pubkeyHex);
        data.put("nonce", nonce);
        data.put("signature", Utils.HEX.encode(Sha256Hash.of(tag.getBytes(StandardCharsets.UTF_8))
                .getBytes()));
        tx.setData(net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(data));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block tokenCreationBlock(Block parent, String tokenHex, long index, String name,
            boolean domain, String domainPred, String tag) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_TOKEN_CREATION);
        block.setHeight(parent.getHeight() + 1L);
        block.setTime(block.getTimeSeconds() + Math.abs(tag.hashCode() % 1000));
        Token token = new Token();
        token.setTokenid(tokenHex);
        token.setTokenindex(index);
        token.setTokenname(name);
        token.setAmount(BigInteger.valueOf(1_000));
        token.setSignnumber(1);
        token.setTokentype(domain ? TokenType.domainname.ordinal() : TokenType.token.ordinal());
        token.setPrevblockhash(index == 0 ? null : Sha256Hash.of(("prev-" + tag)
                .getBytes(StandardCharsets.UTF_8)));
        token.setDomainNameBlockHash(domainPred);
        token.setConfirmed(true);
        if (domain) {
            token.setDomainName(name);
        }
        TokenInfo info = new TokenInfo();
        info.setToken(token);
        info.setMultiSignAddresses(new ArrayList<>());
        Transaction tx = new Transaction(params);
        TransactionOutPoint outpoint = TransactionOutPoint.fromTransactionOutPoint4(params, -1,
                Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH);
        tx.addInput(TransactionInput.fromOutpoint4(params, null, new byte[0], outpoint));
        tx.addOutput(new TransactionOutput(params, tx,
                new Coin(BigInteger.valueOf(1_000), Utils.HEX.decode(tokenHex)),
                new byte[] { 1, 2, 3 }));
        tx.setData(info.toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private SolidityState invokeStakeCheck(Block stake, PostgreSQLFullBlockStore s)
            throws Exception {
        return invokeStakeCheck(stake, null, s);
    }

    private SolidityState invokeStakeCheck(Block stake, Sha256Hash branchAnchor,
            PostgreSQLFullBlockStore s) throws Exception {
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params,
                null, null);
        if (branchAnchor != null) {
            check.withReferenceSlashAnchor(branchAnchor);
        }
        Method method = ServiceBaseCheck.class.getDeclaredMethod("checkStakeDepositSolidity",
                Block.class, boolean.class, net.bigtai.store.BlockStoreInterface.class);
        method.setAccessible(true);
        try {
            return (SolidityState) method.invoke(check, stake, true, s);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            throw e;
        }
    }

    private Connection openOrSkip(String base) {
        try {
            return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException first) {
            try {
                return DriverManager.getConnection(base + "info", USER, PASSWORD);
            } catch (SQLException second) {
                Assumptions.abort("no local PostgreSQL available - skipping");
                throw new IllegalStateException("unreachable");
            }
        }
    }

    private static void set(Object target, String field, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }
}
