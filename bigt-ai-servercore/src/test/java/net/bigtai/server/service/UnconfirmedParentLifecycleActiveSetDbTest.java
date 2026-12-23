package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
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
import net.bigtai.core.BeaconCommitment;
import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.utils.Json;

/**
 * 2026-12-23 latest review follow-up: validation-mode active-set reads must
 * derive accepted lifecycle transitions (STAKE, EXIT, SLASHING) from the
 * validation-mode ancestry facts, not only from confirmation-applied
 * stakeconf/posexit/posslash rows. Parent P accepts the transition; Y confirmed
 * P (ledger rows present), X still has P unconfirmed (no local side effects).
 * Both nodes must expose the same active set and validate a child identically
 * through the production connect validation path.
 */
public class UnconfirmedParentLifecycleActiveSetDbTest {

    private static final String DB_X = "bigtangle_unconf_lifecycle_x";
    private static final String DB_Y = "bigtangle_unconf_lifecycle_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;
    private StakeService stakeService;
    private PQKey seedKey;
    private Block genesis;

    @BeforeEach
    public void setUp() throws Exception {
        resetDatabases();
        params = new TestParams();
        params.setSlotsPerEpoch(32L);
        CasperService.useAttestationPolicy(params);
        seedKey = PQKey.createNew();
        net.bigtai.core.ValidatorPubkeyIndex.register(seedKey.getPubKey());
        genesis = UtilGeneseBlock.createGenesis(params);
        stakeService = new StakeService();
        set(stakeService, "networkParameters", params);
        set(stakeService, "serverConfiguration", null);
        openStores();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (storeX != null) {
            storeX.close();
        }
        if (storeY != null) {
            storeY.close();
        }
    }

    @Test
    public void acceptedStakeOnUnconfirmedParentEntersValidationActiveSetOnBothNodes() throws Exception {
        long spe = params.getSlotsPerEpoch();
        long parentChainlength = 2L * spe; // epoch 2
        PQKey newValidator = PQKey.createNew();

        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            bootstrap(store);
            saveSeedDeposit(store, seedKey);
        }
        Block stake = stakeBlock(genesis, newValidator, StakeService.MIN_STAKE, 1L, false);
        putOnBoth(stake, 1L, false);

        Block parent = beacon(genesis, genesis.getHash(), parentChainlength, Set.of(stake.getHash()),
                nowSeconds());
        putOnBoth(parent, parentChainlength, false);
        putRewardOnBoth(parent, genesis.getHash(), parentChainlength, false);

        Block child = epochStartBeacon(parent, seedKey, parentChainlength, parentChainlength + 1L,
                nowSeconds());

        confirmBeaconOnY(parent, List.of(stake), parentChainlength / spe);

        long activation = StakeService.stakeActivationOf(stake.getHash(), storeY);
        assertTrue(activation >= parentChainlength / spe,
                "precondition: Y recorded the chain-derived stake activation");
        assertNotNull(storeY.getStakeDeposit(newValidator.getPubKey()),
                "precondition: Y applied the accepted stake");

        List<StakeRecord> activeY = storeY.getActiveStakeDepositsOnAncestry(activation,
                parent.getHash());
        assertTrue(pubkeys(activeY).contains(Utils.HEX.encode(newValidator.getPubKey())),
                "precondition: the accepted stake is active on the confirmed node");

        ServiceBaseCheck checkX = check(storeX);
        ServiceBaseCheck checkY = check(storeY);
        List<StakeRecord> activeX = ReferenceVerdicts.validationView(storeX, checkX)
                .getActiveStakeDepositsOnAncestry(activation, parent.getHash());
        assertEquals(pubkeys(activeY), pubkeys(activeX),
                "the unconfirmed-parent validation active set must include the accepted STAKE");
        assertEquals(activation,
                activeX.stream().filter(r -> Utils.HEX.encode(r.getPubkey())
                        .equals(Utils.HEX.encode(newValidator.getPubKey())))
                        .findFirst().orElseThrow().getActivatedEpoch(),
                "the validation node must derive the same confirming-beacon activation");

        assertChildValidatesIdentically(child, checkX, checkY);
    }

    @Test
    public void acceptedExitOnUnconfirmedParentExcludesValidatorOnBothNodes() throws Exception {
        PQKey validator = PQKey.createNew();
        ExitFixture fixture = exitFixture(validator);
        Block exit = exitBlock(genesis, validator, 2L);
        putOnBoth(exit, 2L, false);
        assertFixtureAcceptedOnUnconfirmedParent(fixture, exit, "EXIT", validator,
                parentChainlengthForExitBoundary());
    }

    private void confirmBeacon(PostgreSQLFullBlockStore store, Block beacon, List<Block> accepted,
            long confirmingEpoch) throws Exception {
        store.updateBlockEvaluationConfirmed(beacon.getHash(), true);
        store.updateRewardConfirmed(beacon.getHash(), true);
        BranchFactTestSupport.recordConfirmed(beacon, accepted, store);
        List<BlockWrap> wraps = new ArrayList<>();
        for (Block b : accepted) {
            wraps.add(wrap(store, b));
        }
        PosTransitionService.applyConfirmed(stakeService, wraps, confirmingEpoch,
                params.getSlotsPerEpoch(), -1L, beacon, store);
    }

    @Test
    public void acceptedSlashingOnUnconfirmedParentExcludesValidatorOnBothNodes() throws Exception {
        PQKey validator = PQKey.createNew();
        ExitFixture fixture = exitFixture(validator);
        Block slashing = slashingBlock(fixture.ancestor, validator, validator);
        putOnBoth(slashing, 20L, false);
        assertFixtureAcceptedOnUnconfirmedParent(fixture, slashing, "SLASHING", validator,
                parentChainlengthForExitBoundary());
    }

    @Test
    public void ledgerOnlySlashOnConfirmedAncestorStillExcludesOnUnconfirmedParent() throws Exception {
        long spe = params.getSlotsPerEpoch();
        PQKey validator = PQKey.createNew();
        ExitFixture fixture = exitFixture(validator);
        StakeRecord row = storeY.getStakeDeposit(validator.getPubKey());
        assertNotNull(row, "precondition: baseline validator row exists");
        long ancestorChainlength = chainlengthOf(fixture.ancestor);
        long slashPosition = ancestorChainlength - 1L;
        // Proposal-equivocation slashes have a durable branch ledger row but no
        // AncestryFold lifecycle event. Record the same confirmed ledger fact on
        // both nodes, then confirm a child beacon only on Y.
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            StakeService.recordSlashConfirmedAt(validator.getPubKey(), slashPosition,
                    fixture.ancestor.getHash(), row.getBlockHash(), store);
        }
        long parentChainlength = 10L * spe;
        Block parent = beacon(fixture.ancestor, fixture.ancestor.getHash(), parentChainlength,
                Set.of(), nowSeconds());
        putOnBoth(parent, parentChainlength, false);
        putRewardOnBoth(parent, fixture.ancestor.getHash(), parentChainlength, false);
        Block child = epochStartBeacon(parent, seedKey, parentChainlength, parentChainlength + 1L,
                nowSeconds());
        confirmBeaconOnY(parent, List.of(), parentChainlength / spe);

        long queryEpoch = parentChainlength / spe;
        List<StakeRecord> activeY = storeY.getActiveStakeDepositsOnAncestry(queryEpoch,
                parent.getHash());
        String validatorHex = Utils.HEX.encode(validator.getPubKey());
        assertFalse(pubkeys(activeY).contains(validatorHex),
                "a ledger-only slash confirmed on the ancestor must exclude the validator on Y");

        ServiceBaseCheck checkX = check(storeX);
        ServiceBaseCheck checkY = check(storeY);
        net.bigtai.store.BlockStoreInterface validationX =
                ReferenceVerdicts.validationView(storeX, checkX);
        List<StakeRecord> activeX = validationX
                .getActiveStakeDepositsOnAncestry(queryEpoch, parent.getHash());
        assertEquals(pubkeys(activeY), pubkeys(activeX),
                "the unconfirmed-parent validation set must also consult durable branch ledgers");
        assertChildValidatesIdentically(child, checkX, checkY);
    }

    @Test
    public void topUpAcceptedOnUnconfirmedParentMatchesConfirmedWeight() throws Exception {
        long spe = params.getSlotsPerEpoch();
        PQKey validator = PQKey.createNew();
        ExitFixture fixture = exitFixture(validator);
        Block topUp = stakeBlock(genesis, validator, StakeService.MIN_STAKE, 2L, false);
        putOnBoth(topUp, 2L, false);
        long parentChainlength = 10L * spe;
        Block parent = beacon(fixture.ancestor, fixture.ancestor.getHash(), parentChainlength,
                Set.of(topUp.getHash()), nowSeconds());
        putOnBoth(parent, parentChainlength, false);
        putRewardOnBoth(parent, fixture.ancestor.getHash(), parentChainlength, false);
        Block child = epochStartBeacon(parent, seedKey, parentChainlength, parentChainlength + 1L,
                nowSeconds());
        confirmBeaconOnY(parent, List.of(topUp), parentChainlength / spe);

        long queryEpoch = parentChainlength / spe;
        List<StakeRecord> activeY = storeY.getActiveStakeDepositsOnAncestry(queryEpoch,
                parent.getHash());
        BigInteger expected = StakeService.MIN_STAKE.multiply(BigInteger.valueOf(2));
        assertEquals(expected, amountOf(activeY, validator.getPubKey()),
                "precondition: Y applied the accepted top-up bond");

        ServiceBaseCheck checkX = check(storeX);
        ServiceBaseCheck checkY = check(storeY);
        List<StakeRecord> activeX = ReferenceVerdicts.validationView(storeX, checkX)
                .getActiveStakeDepositsOnAncestry(queryEpoch, parent.getHash());
        assertEquals(expected, amountOf(activeX, validator.getPubKey()),
                "the validation fold must include the top-up accepted on the unconfirmed parent");
        assertEquals(pubkeys(activeY), pubkeys(activeX));
        assertChildValidatesIdentically(child, checkX, checkY);
    }

    @Test
    public void seedReplacementAndExitOnUnconfirmedParentMatchConfirmedNode() throws Exception {
        long spe = params.getSlotsPerEpoch();
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            bootstrap(store);
            saveSeedDeposit(store, seedKey);
        }
        Block replacement = stakeBlock(genesis, seedKey, StakeService.MIN_STAKE, 1L, false);
        putOnBoth(replacement, 1L, false);
        long firstChainlength = 4L * spe;
        Block first = beacon(genesis, genesis.getHash(), firstChainlength,
                Set.of(replacement.getHash()), nowSeconds());
        putOnBoth(first, firstChainlength, false);
        putRewardOnBoth(first, genesis.getHash(), firstChainlength, false);
        Block firstChild = epochStartBeacon(first, seedKey, firstChainlength,
                firstChainlength + 1L, nowSeconds(), true);
        confirmBeaconOnY(first, List.of(replacement), firstChainlength / spe);

        ServiceBaseCheck checkX = check(storeX);
        ServiceBaseCheck checkY = check(storeY);
        net.bigtai.store.BlockStoreInterface validationX =
                ReferenceVerdicts.validationView(storeX, checkX);
        long firstEpoch = firstChainlength / spe;
        List<StakeRecord> activeY = storeY.getActiveStakeDepositsOnAncestry(firstEpoch,
                first.getHash());
        List<StakeRecord> activeX = validationX
                .getActiveStakeDepositsOnAncestry(firstEpoch, first.getHash());
        assertTrue(pubkeys(activeY).contains(Utils.HEX.encode(seedKey.getPubKey())),
                "precondition: the replaced genesis seed stays active at activation 0 on Y");
        assertEquals(pubkeys(activeY), pubkeys(activeX),
                "a genesis-seed re-stake on an unconfirmed parent must keep activation 0");
        assertEquals(0L, activeX.stream()
                .filter(r -> java.util.Arrays.equals(r.getPubkey(), seedKey.getPubKey()))
                .findFirst().orElseThrow().getActivatedEpoch());
        assertChildValidatesIdentically(firstChild, checkX, checkY);

        Block exit = exitBlock(genesis, seedKey, 2L);
        putOnBoth(exit, 2L, false);
        long secondChainlength = 6L * spe;
        Block second = beacon(first, first.getHash(), secondChainlength,
                Set.of(exit.getHash()), nowSeconds());
        putOnBoth(second, secondChainlength, false);
        putRewardOnBoth(second, first.getHash(), secondChainlength, false);
        confirmBeaconOnY(second, List.of(exit), secondChainlength / spe);

        ServiceBaseCheck checkXAfter = check(storeX);
        ServiceBaseCheck checkYAfter = check(storeY);
        net.bigtai.store.BlockStoreInterface validationXAfter =
                ReferenceVerdicts.validationView(storeX, checkXAfter);
        long secondEpoch = secondChainlength / spe;
        List<StakeRecord> activeYAfter = storeY.getActiveStakeDepositsOnAncestry(secondEpoch,
                second.getHash());
        List<StakeRecord> activeXAfter = validationXAfter
                .getActiveStakeDepositsOnAncestry(secondEpoch, second.getHash());
        assertFalse(pubkeys(activeYAfter).contains(Utils.HEX.encode(seedKey.getPubKey())),
                "precondition: the EXIT accepted by the confirmed parent removes the seed on Y");
        assertEquals(pubkeys(activeYAfter), pubkeys(activeXAfter),
                "the unconfirmed-parent fold must exclude the exited branch generation");
        assertTrue(StakeService.isExitedOnAncestry(seedKey.getPubKey(), second.getHash(),
                secondChainlength, validationXAfter),
                "direct validation exit predicate must resolve the branch generation");
    }

    @Test
    public void strictAncestryWalkDefersOnUnconfirmedRawFactReferences() throws Exception {
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            bootstrap(store);
            saveSeedDeposit(store, seedKey);
        }
        PQKey validator = PQKey.createNew();
        Block stake = stakeBlock(genesis, validator, StakeService.MIN_STAKE, 1L, false);
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(stake);
            store.updateBlockEvaluationChainlength(stake.getHash(), 1L);
            store.updateBlockEvaluationConfirmed(stake.getHash(), false);
            store.updateBlockEvaluationSolid(stake.getHash(), 0L);
        }
        long parentChainlength = 2L * params.getSlotsPerEpoch();
        Block parent = beacon(genesis, genesis.getHash(), parentChainlength,
                Set.of(stake.getHash()), nowSeconds());
        putOnBoth(parent, parentChainlength, false);
        putRewardOnBoth(parent, genesis.getHash(), parentChainlength, false);

        // Plain-store (strict) fold must not treat an unconfirmed raw admission
        // fact's declared references as accepted. It has no authoritative summary.
        RuntimeException failure = org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
                () -> AncestryFold.walk(parent.getHash(), parentChainlength, storeX, params),
                "strict ancestry reads of an unconfirmed raw fact with references must defer");
        assertTrue(failure instanceof net.bigtai.exception.VerificationException.MissingDependencyException
                        || failure instanceof net.bigtai.server.data.TransientCheckException,
                "strict raw-fact read must fail as a missing dependency, got " + failure);
    }

    private long chainlengthOf(Block beacon) throws Exception {
        RewardInfo ri = new RewardInfo().parseChecked(
                beacon.getTransactions().get(0).getData());
        return ri.getChainlength();
    }

    private static BigInteger amountOf(List<StakeRecord> records, byte[] pubkey) {
        for (StakeRecord r : records) {
            if (r != null && r.getPubkey() != null
                    && java.util.Arrays.equals(r.getPubkey(), pubkey)) {
                return r.getAmount();
            }
        }
        return null;
    }

    private void assertFixtureAcceptedOnUnconfirmedParent(ExitFixture fixture, Block offence,
            String label, PQKey validator, long parentChainlength) throws Exception {
        long spe = params.getSlotsPerEpoch();
        long queryEpoch = fixture.activationEpoch + 1L;

        List<StakeRecord> activeYBase = storeY.getActiveStakeDepositsOnAncestry(queryEpoch,
                fixture.ancestor.getHash());
        assertTrue(pubkeys(activeYBase).contains(Utils.HEX.encode(validator.getPubKey())),
                "precondition: the active validator is in the baseline active set");

        Block parent = beacon(fixture.ancestor, fixture.ancestor.getHash(), parentChainlength,
                Set.of(offence.getHash()), nowSeconds());
        putOnBoth(parent, parentChainlength, false);
        putRewardOnBoth(parent, fixture.ancestor.getHash(), parentChainlength, false);

        Block child = epochStartBeacon(parent, seedKey, parentChainlength, parentChainlength + 1L,
                nowSeconds());

        confirmBeaconOnY(parent, List.of(offence), parentChainlength / spe);

        List<StakeRecord> activeY = storeY.getActiveStakeDepositsOnAncestry(queryEpoch,
                parent.getHash());
        assertFalse(pubkeys(activeY).contains(Utils.HEX.encode(validator.getPubKey())),
                label + " accepted on confirmed parent must exclude the validator on Y");

        ServiceBaseCheck checkX = check(storeX);
        ServiceBaseCheck checkY = check(storeY);
        net.bigtai.store.BlockStoreInterface validationX =
                ReferenceVerdicts.validationView(storeX, checkX);
        List<StakeRecord> activeX = validationX
                .getActiveStakeDepositsOnAncestry(queryEpoch, parent.getHash());
        assertEquals(pubkeys(activeY), pubkeys(activeX),
                label + " accepted on unconfirmed parent must exclude the validator identically on X");
        if ("SLASHING".equals(label)) {
            assertTrue(StakeService.isSlashedOnAncestry(validator.getPubKey(), parent.getHash(),
                    parentChainlength, validationX),
                    "direct validation lambda must derive the unconfirmed parent's accepted SLASHING");
        } else {
            assertTrue(StakeService.isExitedOnAncestry(validator.getPubKey(), parent.getHash(),
                    parentChainlength, validationX),
                    "direct validation lambda must derive the unconfirmed parent's accepted EXIT");
        }

        assertChildValidatesIdentically(child, checkX, checkY);
    }

    /** A confirmed ancestor carrying an active validator whose generation can be ended by P. */
    private ExitFixture exitFixture(PQKey validator) throws Exception {
        long spe = params.getSlotsPerEpoch();
        long ancestorChainlength = 2L * spe; // epoch 2
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            bootstrap(store);
            saveSeedDeposit(store, seedKey);
        }
        Block stake = stakeBlock(genesis, validator, StakeService.MIN_STAKE, 1L, false);
        putOnBoth(stake, 1L, false);
        Block ancestor = beacon(genesis, genesis.getHash(), ancestorChainlength,
                Set.of(stake.getHash()), nowSeconds());
        putOnBoth(ancestor, ancestorChainlength, false);
        putRewardOnBoth(ancestor, genesis.getHash(), ancestorChainlength, false);

        // Confirm the baseline ancestor on BOTH nodes through the production
        // transition path: local stake row + stakeconf/stakeact + branch fact.
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.updateBlockEvaluationConfirmed(ancestor.getHash(), true);
            store.updateRewardConfirmed(ancestor.getHash(), true);
            BranchFactTestSupport.recordConfirmed(ancestor, List.of(stake), store);
            PosTransitionService.applyConfirmed(stakeService, List.of(wrap(store, stake)),
                    ancestorChainlength / spe, spe, -1L, ancestor, store);
        }
        long activation = StakeService.stakeActivationOf(stake.getHash(), storeY);
        assertTrue(activation >= ancestorChainlength / spe,
                "precondition: the baseline stake has a chain-derived activation");
        assertNotNull(storeY.getStakeDeposit(validator.getPubKey()),
                "precondition: the baseline validator row was applied");
        return new ExitFixture(ancestor, activation);
    }

    private long parentChainlengthForExitBoundary() {
        return 3L * params.getSlotsPerEpoch(); // epoch 3, after the baseline epoch 2
    }

    private void assertChildValidatesIdentically(Block child, ServiceBaseCheck checkX,
            ServiceBaseCheck checkY) throws Exception {
        SolidityState stateX = checkX.checkChainSolidity(child, false, storeX);
        SolidityState stateY = checkY.checkChainSolidity(child, false, storeY);
        assertEquals(SolidityState.State.Success, stateY.getState(),
                "the child must validate on the confirmed-parent node, got " + stateY);
        assertEquals(stateY.getState(), stateX.getState(),
                "the same child must validate identically on the unconfirmed-parent node, got " + stateX);
    }

    private record ExitFixture(Block ancestor, long activationEpoch) {
    }

    // ---- production-shaped fixture helpers --------------------------------

    private void confirmBeaconOnY(Block beacon, List<Block> accepted, long confirmingEpoch)
            throws Exception {
        storeY.updateBlockEvaluationConfirmed(beacon.getHash(), true);
        storeY.updateRewardConfirmed(beacon.getHash(), true);
        BranchFactTestSupport.recordConfirmed(beacon, accepted, storeY);
        List<BlockWrap> wraps = new ArrayList<>();
        for (Block b : accepted) {
            wraps.add(wrap(storeY, b));
        }
        PosTransitionService.applyConfirmed(stakeService, wraps, confirmingEpoch,
                params.getSlotsPerEpoch(), -1L, beacon, storeY);
    }

    private void bootstrap(PostgreSQLFullBlockStore store) throws Exception {
        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        store.updateBlockEvaluationSolid(genesis.getHash(), 2L);
        store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
        store.updateRewardConfirmed(genesis.getHash(), true);
    }

    private void putOnBoth(Block block, long chainlength, boolean confirmed) throws Exception {
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.put(block);
            store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
            store.updateBlockEvaluationConfirmed(block.getHash(), confirmed);
            store.updateBlockEvaluationSolid(block.getHash(), 0L);
        }
    }

    private void putRewardOnBoth(Block beacon, Sha256Hash prevReward, long chainlength,
            boolean confirmed) throws Exception {
        for (PostgreSQLFullBlockStore store : List.of(storeX, storeY)) {
            store.insertReward(beacon.getHash(), prevReward, chainlength);
            store.updateRewardConfirmed(beacon.getHash(), confirmed);
        }
    }

    private BlockWrap wrap(PostgreSQLFullBlockStore store, Block block) throws Exception {
        return new BlockWrap(block, store.getBlockEvaluationsByhashs(block.getHash()), params);
    }

    private ServiceBaseCheck check(PostgreSQLFullBlockStore store) throws Exception {
        CacheBlockService cache = new CacheBlockService();
        Field mapperField = CacheBlockService.class.getDeclaredField("jsonmapper");
        mapperField.setAccessible(true);
        mapperField.set(cache, Json.jsonmapper());
        return new ServiceBaseCheck(mock(ServerConfiguration.class), params, cache, Json.jsonmapper());
    }

    private long nowSeconds() {
        return System.currentTimeMillis() / 1000L;
    }

    private Block stakeBlock(Block parent, PQKey depositor, BigInteger amount, long height,
            boolean unconfirmedFunding) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_STAKE);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        if (unconfirmedFunding) {
            tx.addInput(Sha256Hash.of("unconfirmed-stake-funding".getBytes()),
                    Sha256Hash.of("unconfirmed-stake-funding-tx".getBytes()), 0L,
                    new net.bigtai.script.Script(new byte[] { 0x51 }));
        }
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            byte[] pubkey = depositor.getPubKey();
            out.writeInt(pubkey.length);
            out.write(pubkey);
            byte[] creds = depositor.getPubKeyHash();
            out.writeInt(creds.length);
            out.write(creds);
            out.writeInt(0); // proofOfPossession length (absent in fixture)
            byte[] randaoCommitment = net.bigtai.server.service.RandaoService.proposerCommitment(depositor);
            out.writeInt(randaoCommitment == null ? 0 : randaoCommitment.length);
            if (randaoCommitment != null) {
                out.write(randaoCommitment);
            }
        }
        tx.setData(bytes.toByteArray());
        tx.addOutput(new Coin(amount, net.bigtai.params.NetworkParameters.BIGT_AI_TOKENID), depositor);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block exitBlock(Block parent, PQKey validator, long height) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_EXIT);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        tx.setData(("{\"pubkey\":\"" + Utils.HEX.encode(validator.getPubKey()) + "\"}")
                .getBytes(StandardCharsets.UTF_8));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block slashingBlock(Block parent, PQKey offender, PQKey reporter) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        block.setHeight(20);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        long spe = params.getSlotsPerEpoch();
        AttestationData a1 = vote(offender, 8L, genesis.getHash(), parent.getHash(), "slash-a");
        AttestationData a2 = vote(offender, 8L, genesis.getHash(), parent.getHash(), "slash-b");
        Map<String, Object> data = new HashMap<>();
        data.put("attestation1", a1);
        data.put("attestation2", a2);
        data.put("reporter", Utils.HEX.encode(reporter.getPubKey()));
        tx.setData(Json.jsonmapper().writeValueAsBytes(data));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private AttestationData vote(PQKey key, long targetEpoch, Sha256Hash source, Sha256Hash target,
            String head) throws Exception {
        long spe = params.getSlotsPerEpoch();
        AttestationData a = new AttestationData();
        long slotEpoch = targetEpoch + 2_000_000L;
        long slot = AttestationData.assignedSlot(key.getPubKey(), slotEpoch, spe);
        a.setSlot(slot);
        a.setEpoch(slotEpoch);
        a.setSourceEpoch(Math.max(0L, targetEpoch - 1));
        a.setTargetEpoch(targetEpoch);
        a.setSourceCheckpoint(source);
        a.setTargetCheckpoint(target);
        a.setBeaconBlockHash(Sha256Hash.of(head.getBytes(StandardCharsets.UTF_8)));
        a.setValidatorPubkey(key.getPubKey());
        AttestationSigner.sign(a, key, params);
        return a;
    }

    private Block beacon(Block parent, Sha256Hash prevReward, long chainlength,
            Set<Sha256Hash> refs, long timeSeconds) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        block.setTime(timeSeconds);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(prevReward, new HashSet<>(refs), chainlength).toByteArray());
        block.addTransaction(tx);
        long slot = Math.max(0L, chainlength - 1L);
        SlotData sd = new SlotData(slot, slot / params.getSlotsPerEpoch(), 0, parent.getHash());
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(CasperService.computeAttestationRoot(new ArrayList<>()));
        block.addTransaction(SlotDataCodec.toTransaction(params, sd));
        block.invalidateTransactionHashes();
        return block;
    }

    private Block epochStartBeacon(Block parent, PQKey proposer, long slot, long chainlength,
            long timeSeconds) throws Exception {
        return epochStartBeacon(parent, proposer, slot, chainlength, timeSeconds, false);
    }

    private Block epochStartBeacon(Block parent, PQKey proposer, long slot, long chainlength,
            long timeSeconds, boolean committedReveal) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(parent.getHeight() + 1);
        block.setLastMiningRewardBlock(chainlength);
        block.setTime(timeSeconds);

        RewardInfo ri = new RewardInfo(parent.getHash(), new HashSet<>(), chainlength);
        Transaction rewardTx = new Transaction(params);
        rewardTx.setData(ri.toByteArray());
        block.addTransaction(rewardTx);

        SlotData sd = new SlotData(slot, slot / params.getSlotsPerEpoch(), 0, parent.getHash());
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(CasperService.computeAttestationRoot(new ArrayList<>()));
        Transaction slotTx = SlotDataCodec.toTransaction(params, sd);
        block.addTransaction(slotTx);
        sd.setProposerSignature(new byte[0]);
        slotTx.setData(SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        block.invalidateTransactionHashes();
        if (committedReveal) {
            StakeRecord committedRecord = new StakeRecord(proposer.getPubKey(),
                    StakeService.MIN_STAKE, proposer.getPubKeyHash());
            committedRecord.setRandaoCommitment(
                    net.bigtai.server.service.RandaoService.proposerCommitment(proposer));
            sd.setProposerReveal(net.bigtai.server.service.RandaoService
                    .proposerRevealForProposal(committedRecord, proposer, sd.getSlot(), null));
        } else {
            sd.setProposerReveal(net.bigtai.server.service.RandaoService
                    .bootstrapProposerReveal(proposer.getPubKey(), sd.getSlot()));
        }
        sd.setProposerSignature(proposer.sign(BeaconCommitment.compute(block, sd)).serialize());
        slotTx.setData(SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        block.invalidateTransactionHashes();
        return block;
    }

    private void saveSeedDeposit(PostgreSQLFullBlockStore store, PQKey key) throws Exception {
        StakeRecord r = new StakeRecord(key.getPubKey(), StakeService.MIN_STAKE, key.getPubKeyHash());
        r.setBlockHash(null);
        r.setTxHash(net.bigtai.store.GenesisValidatorSeeds.seedMarker(key.getPubKey()));
        r.setActivatedEpoch(0);
        store.saveStakeDeposit(r);
    }

    private static List<String> pubkeys(List<StakeRecord> records) {
        List<String> keys = new ArrayList<>();
        for (StakeRecord r : records) {
            keys.add(Utils.HEX.encode(r.getPubkey()));
        }
        keys.sort(String::compareTo);
        return keys;
    }

    private void resetDatabases() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            for (String db : new String[] { DB_X, DB_Y }) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + db);
                s.execute("CREATE DATABASE " + db);
            }
        } finally {
            try {
                maintenance.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
    }

    private void openStores() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        storeX = newStore(base + DB_X);
        storeY = newStore(base + DB_Y);
    }

    private PostgreSQLFullBlockStore newStore(String url) throws Exception {
        PostgreSQLFullBlockStore store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(url, USER, PASSWORD));
        store.create();
        return store;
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
