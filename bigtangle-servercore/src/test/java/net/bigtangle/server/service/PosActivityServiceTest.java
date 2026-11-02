package net.bigtangle.server.service;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Proxy;
import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.math.BigInteger;

import org.junit.jupiter.api.Test;

import net.bigtangle.core.Block;
import net.bigtangle.core.BlockType;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.RewardInfo;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.StakeRecord;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.params.TestParams;
import net.bigtangle.server.service.PosActivityService.State;
import net.bigtangle.store.BlockStoreInterface;

class PosActivityServiceTest {
    private final Block genesis = UtilGeneseBlock.createGenesis(TestParams.get());
    private final Map<Sha256Hash, Block> blocks = new HashMap<>();
    private final Set<Sha256Hash> confirmed = new HashSet<>();
    private final BlockStoreInterface store = (BlockStoreInterface) Proxy.newProxyInstance(
            BlockStoreInterface.class.getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
            (proxy, method, arguments) -> switch (method.getName()) {
                case "get" -> blocks.get(arguments[0]);
                case "getRewardConfirmed" -> confirmed.contains(arguments[0]);
                case "getPosState" -> null;
                case "close" -> null;
                default -> throw new UnsupportedOperationException(method.getName());
            });

    private Block beacon(Block parent, Set<Sha256Hash> references) {
        Block beacon = Block.createBlock(TestParams.get(), parent, parent);
        beacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo reward = new RewardInfo();
        reward.setPrevRewardHash(parent.getHash());
        reward.setBlocks(references);
        Transaction transaction = new Transaction(TestParams.get());
        transaction.setData(reward.toByteArray());
        beacon.addTransaction(transaction);
        blocks.put(beacon.getHash(), beacon);
        confirmed.add(beacon.getHash());
        return beacon;
    }

    @Test
    void emptyAndSettledChainsBecomeIdle() throws Exception {
        assertEquals(State.IDLE, PosActivityService.canonicalActivity(store,
                genesis.getHash(), genesis.getHash()).state());
        Block child = beacon(genesis, Set.of());
        assertEquals(State.IDLE, PosActivityService.canonicalActivity(store,
                child.getHash(), genesis.getHash()).state());
    }

    @Test
    void workloadDrainsUntilItsAnchorFinalizesNotTheLatestTip() throws Exception {
        Block work = Block.createBlock(TestParams.get(), genesis, genesis);
        work.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        blocks.put(work.getHash(), work);
        Block anchor = beacon(genesis, Set.of(work.getHash()));
        Block continuation = beacon(anchor, Set.of());
        assertEquals(State.DRAINING, PosActivityService.canonicalActivity(store,
                continuation.getHash(), genesis.getHash()).state());
        assertEquals(State.IDLE, PosActivityService.canonicalActivity(store,
                continuation.getHash(), anchor.getHash()).state());
    }

    @Test
    void initialReferencesDoNotKeepConsensusRunning() throws Exception {
        blocks.put(genesis.getHash(), genesis);
        Block child = beacon(genesis, Set.of(genesis.getHash()));
        assertEquals(State.IDLE, PosActivityService.canonicalActivity(store,
                child.getHash(), genesis.getHash()).state());
    }

    @Test
    void missingHistoryAndOffChainAnchorsNeverProveIdle() throws Exception {
        Block child = beacon(genesis, Set.of());
        confirmed.clear();
        assertEquals(State.UNKNOWN, PosActivityService.canonicalActivity(store,
                child.getHash(), genesis.getHash()).state());
        assertTrue(new PosActivityService.Activity(State.UNKNOWN, "read failed").runDuties());
    }

    @Test
    void incompleteScanCannotHideWorkAndFreshScanCanWakeIdle() {
        assertEquals(State.UNKNOWN, PosActivityService.candidateActivity(0, false).state());
        assertFalse(PosActivityService.candidateActivity(0, true).runDuties());
        assertEquals(State.ACTIVE, PosActivityService.candidateActivity(1, false).state());
        assertTrue(PosActivityService.candidateActivity(1, true).runDuties());
    }

    @Test
    void activationAndExitKeepDrainingUntilSettled() throws Exception {
        StakeRecord deposit = new StakeRecord();
        deposit.setActivatedEpoch(3);
        assertEquals(State.DRAINING, PosActivityService.lifecycleActivity(List.of(deposit), 2, store).state());
        assertEquals(State.IDLE, PosActivityService.lifecycleActivity(List.of(deposit), 3, store).state());
        deposit.setExiting(true);
        deposit.setWithdrawableEpoch(10);
        assertEquals(State.DRAINING, PosActivityService.lifecycleActivity(List.of(deposit), 11, store).state());
        assertEquals(State.IDLE, PosActivityService.lifecycleActivity(List.of(), 11, store).state());
    }

    private static Object field(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        if (value != null) {
            field.set(target, value);
        }
        return field.get(target);
    }

    @Test
    void idleSkipsDirectProposalAndDoesNotConsumeDutyOrSigningSlots() throws Exception {
        PosActivityService idle = new PosActivityService() {
            @Override
            public Activity evaluate(BlockStoreInterface ignored) {
                return new Activity(State.IDLE, "settled");
            }
        };
        SlotService slots = new SlotService();
        field(slots, "posActivityService", idle);
        assertNull(slots.proposeBeaconBlock(12, null, store));

        ValidatorDutyService duty = new ValidatorDutyService();
        field(duty, "slotService", slots);
        field(duty, "posActivityService", idle);
        field(duty, "storeService", new StoreService() {
            @Override
            public BlockStoreInterface getStore() { return store; }
        });
        duty.setValidatorKey(PQKey.createNew());
        duty.performDuty();
        duty.performDuty();
        assertEquals(-1L, field(duty, "lastDutySlot", null));
        assertEquals(-1L, field(duty, "lastProposedSlot", null));
        assertEquals(-1L, field(duty, "lastAttestedSlot", null));
    }

    @Test
    void activationIsExplicitAndHistoricalBlocksKeepLegacyRules() {
        try {
            assertThrows(IllegalArgumentException.class, () -> OnDemandConsensus.configure(1));
            OnDemandConsensus.configure(50);
            assertFalse(OnDemandConsensus.active(49));
            assertTrue(OnDemandConsensus.active(50));
        } finally {
            OnDemandConsensus.configure(-1);
        }
    }

    @Test
    void parentSnapshotSurvivesIdleAndPaysAllFeesWithoutPriorVoters() throws Exception {
        PQKey validator = PQKey.createNew();
        StakeRecord stake = new StakeRecord(validator.getPubKey(), StakeService.MIN_STAKE, validator.getPubKeyHash());
        byte[] snapshot = net.bigtangle.utils.Json.jsonmapper().writeValueAsBytes(
                new OnDemandConsensus.Snapshot(List.of(stake), Set.of()));
        BlockStoreInterface snapshots = (BlockStoreInterface) Proxy.newProxyInstance(
                BlockStoreInterface.class.getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, arguments) -> {
                    if (method.getName().equals("getPosState")
                            && arguments[1].equals("snapshot_" + genesis.getHash())) {
                        return snapshot;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        assertEquals(0, OnDemandConsensus.proposer(1_000_000, genesis.getHash(), snapshots));
        Map<String, BigInteger> rewards = OnDemandConsensus.rewards(BigInteger.valueOf(123),
                1_000_000, genesis.getHash(), snapshots, TestParams.get());
        assertEquals(BigInteger.valueOf(123), rewards.values().stream().reduce(BigInteger.ZERO, BigInteger::add));
    }

    @Test
    void proposalReservationSurvivesRestartAndFailsClosed() throws Exception {
        Map<String, byte[]> records = new HashMap<>();
        BlockStoreInterface reservations = (BlockStoreInterface) Proxy.newProxyInstance(
                BlockStoreInterface.class.getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "getPosState" -> records.get(arguments[1]);
                    case "savePosState" -> { records.put((String) arguments[1], (byte[]) arguments[2]); yield null; }
                    case "commitDatabaseBatchWrite" -> null;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        byte[] pubkey = new byte[] { 1, 2, 3 };
        assertTrue(OnDemandConsensus.reserveProposal(12, pubkey, reservations));
        assertFalse(OnDemandConsensus.reserveProposal(12, pubkey, reservations));
        assertFalse(OnDemandConsensus.reserveProposal(11, pubkey, reservations));
        assertTrue(OnDemandConsensus.reserveProposal(13, pubkey, reservations));
        BlockStoreInterface unavailable = (BlockStoreInterface) Proxy.newProxyInstance(
                BlockStoreInterface.class.getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, arguments) -> { throw new net.bigtangle.exception.BlockStoreException("offline"); });
        assertThrows(net.bigtangle.exception.BlockStoreException.class,
                () -> OnDemandConsensus.reserveProposal(14, pubkey, unavailable));
    }
}