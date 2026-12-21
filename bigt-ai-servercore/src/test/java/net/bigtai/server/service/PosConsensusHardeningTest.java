package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.StakeRecord;

public class PosConsensusHardeningTest {

    @Test
    public void signingGuardRetainsTargetAcrossSlotsAndRestart() {
        DutyStore store = new DutyStore();
        ValidatorDutyService duty = new ValidatorDutyService();
        assertTrue(duty.reserveAttestation(signingVote(100, 2, 3, 7), store.proxy()));
        // Same target epoch with different slot/head is now a slashable double
        // vote (2026-12-23 review item 4), so the guard refuses it.
        assertFalse(duty.reserveAttestation(signingVote(101, 2, 3, 7), store.proxy()));
        assertFalse(duty.reserveAttestation(signingVote(102, 2, 3, 8), store.proxy()));
        ValidatorDutyService restarted = new ValidatorDutyService();
        assertFalse(restarted.reserveAttestation(signingVote(103, 2, 3, 8), store.proxy()));
        assertTrue(restarted.reserveAttestation(signingVote(104, 3, 4, 9), store.proxy()));
    }

    @Test
    public void signingGuardRejectsEpochRegressionAndChangedSlotContent() {
        DutyStore store = new DutyStore();
        ValidatorDutyService duty = new ValidatorDutyService();
        AttestationData original = signingVote(100, 2, 3, 7);
        assertTrue(duty.reserveAttestation(original, store.proxy()));
        assertTrue(duty.reserveAttestation(original, store.proxy()));
        assertFalse(duty.reserveAttestation(signingVote(100, 1, 3, 7), store.proxy()));
        // C4: a lower source with a higher target is one direction of a
        // surround, so the guard must refuse it (the H8 allowance is reversed).
        assertFalse(duty.reserveAttestation(signingVote(101, 1, 4, 8), store.proxy()));
        assertFalse(duty.reserveAttestation(signingVote(101, 2, 2, 8), store.proxy()));
        assertFalse(duty.reserveAttestation(signingVote(99, 2, 3, 7), store.proxy()));
    }

    @Test
    public void signingGuardFailsClosedOnStorageErrors() {
        for (String operation : List.of("getPosState", "savePosState", "commitDatabaseBatchWrite")) {
            DutyStore store = new DutyStore();
            store.failedOperation = operation;
            assertFalse(new ValidatorDutyService().reserveAttestation(signingVote(100, 2, 3, 7), store.proxy()),
                    operation + " must not permit signing");
        }
    }

    @Test
    public void prunedDutyHistoryWalkFailsClosed() {
        PrunedHistoryStore store = new PrunedHistoryStore();
        ValidatorDutyService duty = new ValidatorDutyService();
        assertFalse(duty.reserveAttestation(signingVote(101, 2, 3, 7), store.proxy()),
                "a pruned confirmed-history walk cannot prove absence of a prior vote");
        assertFalse(store.records.containsKey("duty/attestation_guard_"
                + Sha256Hash.of(new byte[] { 1, 2, 3 })));
    }

    @Test
    public void legacyDutyMigrationFailsClosedWithoutAnExplicitFloor() {
        String migrate = System.getProperty("pos.duty.migrateLegacy");
        String floor = System.getProperty("pos.duty.migrateLegacyFloorEpoch");
        try {
            System.clearProperty("pos.duty.migrateLegacy");
            System.clearProperty("pos.duty.migrateLegacyFloorEpoch");
            assertFalse(ValidatorDutyService.legacyDutyMigrationEnabled(),
                    "legacy migration must be disabled by default");

            DutyStore store = new DutyStore();
            store.records.put("duty/attested",
                    "100:old-head:old-target".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            ValidatorDutyService duty = new ValidatorDutyService();
            // A restored node with only the peer's legacy row must not seed its
            // guard from a candidate vote and sign unknown history.
            assertFalse(duty.reserveAttestation(signingVote(101, 2, 3, 7), store.proxy()));
            assertFalse(store.records.containsKey("duty/attestation_guard_"
                    + Sha256Hash.of(new byte[] { 1, 2, 3 })));

            // Opting in without a floor still refuses.
            System.setProperty("pos.duty.migrateLegacy", "true");
            assertFalse(duty.reserveAttestation(signingVote(101, 2, 3, 7), store.proxy()));
            System.setProperty("pos.duty.migrateLegacyFloorEpoch", "not-a-number");
            assertFalse(duty.reserveAttestation(signingVote(101, 2, 3, 7), store.proxy()));

            // A candidate at or below the floor is refused too.
            System.setProperty("pos.duty.migrateLegacyFloorEpoch", "7");
            assertFalse(duty.reserveAttestation(signingVote(101, 6, 7, 9), store.proxy()));
            assertFalse(store.records.containsKey("duty/attestation_guard_"
                    + Sha256Hash.of(new byte[] { 1, 2, 3 })));
        } finally {
            restoreProperty("pos.duty.migrateLegacy", migrate);
            restoreProperty("pos.duty.migrateLegacyFloorEpoch", floor);
        }
    }

    @Test
    public void explicitFloorAllowsLegacyMigrationAndInstallsThePerKeyGuard() {
        String migrate = System.getProperty("pos.duty.migrateLegacy");
        String floor = System.getProperty("pos.duty.migrateLegacyFloorEpoch");
        try {
            System.setProperty("pos.duty.migrateLegacy", "true");
            System.setProperty("pos.duty.migrateLegacyFloorEpoch", "1");
            DutyStore store = new DutyStore();
            store.records.put("duty/attested",
                    "100:old-head:old-target".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            ValidatorDutyService duty = new ValidatorDutyService();
            assertTrue(duty.reserveAttestation(signingVote(101, 2, 3, 7), store.proxy()),
                    "target epoch 3 is strictly above the explicit floor 1");
            // The migration installed a per-validator guard: from here on the
            // normal slashing rules apply and a regression is refused.
            assertFalse(duty.reserveAttestation(signingVote(100, 2, 3, 7), store.proxy()));
            assertTrue(duty.reserveAttestation(signingVote(102, 3, 4, 9), store.proxy()));
            // A different key without its own record also gets migrated above
            // the same operator floor.
            AttestationData other = signingVote(103, 4, 5, 11);
            other.setValidatorPubkey(new byte[] { 4, 5, 6 });
            assertTrue(duty.reserveAttestation(other, store.proxy()));
        } finally {
            restoreProperty("pos.duty.migrateLegacy", migrate);
            restoreProperty("pos.duty.migrateLegacyFloorEpoch", floor);
        }
    }

    private static void restoreProperty(String name, String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }

    @Test
    public void legacyDutyMigrationOnlyTriggersWithoutAPerKeyRecord() {
        byte[] legacy = "1:a:b".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(ValidatorDutyService.needsLegacyDutyMigration(null, legacy));
        assertFalse(ValidatorDutyService.needsLegacyDutyMigration(new byte[] { 1 }, legacy));
        assertFalse(ValidatorDutyService.needsLegacyDutyMigration(null, null));
    }

    @Test
    public void signingGuardRejectsDegenerateSourceTargetLink() {
        DutyStore store = new DutyStore();
        ValidatorDutyService duty = new ValidatorDutyService();
        // source == target: a degenerate link (justifying an epoch from itself).
        assertFalse(duty.reserveAttestation(signingVote(100, 2, 2, 7), store.proxy()));
        // source > target: an epoch regression.
        assertFalse(duty.reserveAttestation(signingVote(100, 3, 2, 7), store.proxy()));
        // A clean strictly-forward link still signs.
        assertTrue(duty.reserveAttestation(signingVote(101, 2, 3, 7), store.proxy()));
        // The degenerate link stays refused even after valid history, and does
        // not corrupt the record: the next forward link still signs.
        assertFalse(duty.reserveAttestation(signingVote(102, 3, 3, 8), store.proxy()));
        assertTrue(duty.reserveAttestation(signingVote(103, 3, 4, 9), store.proxy()));
    }

    @Test
    public void linkSignabilityRequiresStrictlyForwardEpochs() {
        assertTrue(ValidatorDutyService.linkIsSignable(2, 3));
        assertFalse(ValidatorDutyService.linkIsSignable(2, 2));
        assertFalse(ValidatorDutyService.linkIsSignable(3, 2));
        assertFalse(ValidatorDutyService.linkIsSignable(0, 0));
    }

    // ---- Proposal serialization: bounded skips while a pending child exists ----

    @Test
    public void pendingChildSerializesProposalsWithBoundedSkips() {
        SlotService svc = new SlotService();
        PendingChildStore store = new PendingChildStore();
        Sha256Hash tip = h(1);

        store.pending = true;
        assertTrue(svc.shouldSerializeProposal(store.proxy(), tip, 2),
                "first turn with a pending child must skip");
        assertTrue(svc.shouldSerializeProposal(store.proxy(), tip, 2),
                "second turn must skip");
        assertFalse(svc.shouldSerializeProposal(store.proxy(), tip, 2),
                "third turn proposes anyway (bounded — a stuck child cannot freeze proposals)");
        assertTrue(svc.shouldSerializeProposal(store.proxy(), tip, 2),
                "a fresh window starts after the bounded proposal");

        store.pending = false;
        assertFalse(svc.shouldSerializeProposal(store.proxy(), tip, 2),
                "no pending child: proposals are never serialized");
        assertFalse(svc.shouldSerializeProposal(store.proxy(), tip, 2));

        store.pending = true;
        assertTrue(svc.shouldSerializeProposal(store.proxy(), h(2), 3),
                "a moved confirmed tip starts a fresh window and skips");
    }

    private static class PendingChildStore implements java.lang.reflect.InvocationHandler {
        boolean pending;

        net.bigtai.store.BlockStoreInterface proxy() {
            return (net.bigtai.store.BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { net.bigtai.store.BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] arguments) {
            switch (method.getName()) {
                case "hasUnconfirmedRewardChild":
                    return pending;
                case "toString":
                    return "PendingChildStore(pending=" + pending + ")";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == arguments[0];
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        }
    }

    @Test
    public void sameEpochConflictDetectsChangedTargetOrSource() {
        AttestationData previous = signingVote(100, 2, 3, 7); // sourceCheckpoint = h(2)
        // Byte-identical vote for the same target epoch: no conflict.
        assertFalse(ValidatorDutyService.sameEpochConflict(previous, signingVote(100, 2, 3, 7)));
        // Same target epoch, different slot/head: slashable under the 2026-12-23
        // same-target-epoch double-vote rule, so the signer must refuse it.
        assertTrue(ValidatorDutyService.sameEpochConflict(previous, signingVote(101, 2, 3, 7)));
        // Same target epoch, different target checkpoint: conflict (boundary reorg).
        assertTrue(ValidatorDutyService.sameEpochConflict(previous, signingVote(102, 2, 3, 8)));
        // Same target epoch, source advanced within the epoch: conflict.
        assertTrue(ValidatorDutyService.sameEpochConflict(previous, signingVote(103, 3, 3, 7)));
        // Different target epoch is never a same-epoch conflict.
        assertFalse(ValidatorDutyService.sameEpochConflict(previous, signingVote(104, 3, 4, 9)));
    }

    @Test
    public void sameSourceEpochConflictDetectsChangedSourceCheckpoint() {
        AttestationData previous = signingVote(100, 2, 3, 7); // sourceCheckpoint = h(2)
        AttestationData same = signingVote(101, 2, 3, 7);     // sourceCheckpoint = h(2)
        assertFalse(ValidatorDutyService.sameSourceEpochConflict(previous, same));
        // Same source epoch, reorged justified source checkpoint: conflict.
        AttestationData changed = signingVote(102, 2, 4, 9);
        changed.setSourceCheckpoint(h(5));
        assertTrue(ValidatorDutyService.sameSourceEpochConflict(previous, changed));
        // A later source epoch is not the same-source rule.
        AttestationData later = signingVote(103, 3, 4, 9);
        later.setSourceCheckpoint(h(5));
        assertFalse(ValidatorDutyService.sameSourceEpochConflict(previous, later));
    }

    @Test
    public void guardPredicateCoversRegressionsAndWithinEpochChanges() {
        AttestationData previous = signingVote(100, 2, 3, 7); // slot 100, 2->3, target h(7)

        // Forward target-epoch progression is accepted; a different vote for
        // the SAME target epoch is refused as a double vote.
        assertTrue(ValidatorDutyService.guardWouldRefuse(previous, signingVote(101, 2, 3, 7)));
        assertFalse(ValidatorDutyService.guardWouldRefuse(previous, signingVote(102, 3, 4, 9)));
        // Target epoch regression (post-reorg chain rollback) — the class that
        // spammed refusals live during the 0.6.68 catch-up: must be pre-screened.
        assertTrue(ValidatorDutyService.guardWouldRefuse(previous, signingVote(104, 2, 2, 7)));
        // Source epoch regression.
        assertTrue(ValidatorDutyService.guardWouldRefuse(previous, signingVote(105, 1, 3, 7)));
        // Slot regression.
        assertTrue(ValidatorDutyService.guardWouldRefuse(previous, signingVote(99, 2, 3, 7)));
        // Same slot with different content.
        assertTrue(ValidatorDutyService.guardWouldRefuse(previous, signingVote(100, 2, 3, 8)));
    }

    private static AttestationData signingVote(long slot, long sourceEpoch, long targetEpoch, int target) {
        AttestationData vote = att(slot, sourceEpoch, targetEpoch, h((int) slot), h(target));
        vote.setSourceCheckpoint(h((int) sourceEpoch));
        vote.setValidatorPubkey(new byte[] { 1, 2, 3 });
        return vote;
    }

    private static class DutyStore implements java.lang.reflect.InvocationHandler {
        private final java.util.Map<String, byte[]> records = new java.util.HashMap<>();
        private String failedOperation;

        net.bigtai.store.BlockStoreInterface proxy() {
            return (net.bigtai.store.BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { net.bigtai.store.BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] arguments) throws Throwable {
            if (method.getName().equals(failedOperation)) {
                throw new IllegalStateException("storage unavailable");
            }
            return switch (method.getName()) {
                case "getPosState" -> records.get(arguments[0] + "/" + arguments[1]);
                case "savePosState" -> {
                    records.put(arguments[0] + "/" + arguments[1], (byte[]) arguments[2]);
                    yield null;
                }
                case "getMaxConfirmedReward" -> null;
                case "commitDatabaseBatchWrite" -> null;
                default -> throw new UnsupportedOperationException(method.getName());
            };
        }
    }

    private static class PrunedHistoryStore implements java.lang.reflect.InvocationHandler {
        private final java.util.Map<String, byte[]> records = new java.util.HashMap<>();
        private final Sha256Hash tip = h(77);

        net.bigtai.store.BlockStoreInterface proxy() {
            return (net.bigtai.store.BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { net.bigtai.store.BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] arguments) {
            switch (method.getName()) {
                case "getPosState":
                    return records.get(arguments[0] + "/" + arguments[1]);
                case "savePosState":
                    records.put(arguments[0] + "/" + arguments[1], (byte[]) arguments[2]);
                    return null;
                case "getMaxConfirmedReward":
                    return new net.bigtai.core.TXReward(tip, true, false, h(76), null, 1L);
                case "get":
                    return null;
                case "isBlockPruned":
                    return true;
                case "getRewardConfirmed":
                    return true;
                case "getStakeDeposit": {
                    StakeRecord stake = new StakeRecord((byte[]) arguments[0],
                            net.bigtai.server.service.StakeService.MIN_STAKE,
                            Sha256Hash.of((byte[]) arguments[0]).getBytes());
                    stake.setActivatedEpoch(0);
                    return stake;
                }
                case "getParams":
                    return net.bigtai.params.TestParams.get();
                case "commitDatabaseBatchWrite":
                    return null;
                case "toString":
                    return "PrunedHistoryStore";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == arguments[0];
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        }
    }

    private static AttestationData att(long slot, long sourceEpoch, long targetEpoch,
            Sha256Hash head, Sha256Hash target) {
        AttestationData a = new AttestationData();
        a.setSlot(slot);
        a.setEpoch(slot / 32);
        a.setSourceEpoch(sourceEpoch);
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(head);
        a.setTargetCheckpoint(target);
        return a;
    }

    private static Sha256Hash h(int b) {
        return Sha256Hash.of(new byte[] { (byte) b });
    }

    // ---- 1.2: double-vote detection must cover BOTH Ethereum forms ----

    @Test
    public void doubleVoteSameSlotDifferentHead() {
        AttestationData a = att(10, 0, 0, h(1), h(1));
        AttestationData b = att(10, 0, 0, h(2), h(1));
        assertTrue(SlashingService.isDoubleVote(a, b));
    }

    @Test
    public void sameTargetEpochDifferentTargetRootIsDoubleVote() {
        // K10 (2026-12-02): form (b) is ENABLED. Honest targets are the cached
        // chain-derived canonical checkpoint (the duty service abstains on a
        // transient one) and the signing guard refuses a second target for the
        // same epoch, so only a key that lost or duplicated its duty history
        // can produce this pair. See SlashingService.isDoubleVote.
        AttestationData a = att(33, 0, 1, h(1), h(1));
        AttestationData b = att(40, 0, 1, h(2), h(2));
        assertTrue(SlashingService.isDoubleVote(a, b));
        assertTrue(SlashingService.isDoubleVote(b, a));
    }

    @Test
    public void sameTargetEpochWithATransientTargetIsNotDoubleVote() {
        // Null and zero targets are the transient placeholder, not a finality
        // vote. They must never form form (b), or a node that signed a
        // placeholder and later the canonical boundary would be slashed.
        Sha256Hash real = h(1);
        assertFalse(SlashingService.isDoubleVote(att(33, 0, 1, h(1), null),
                att(40, 0, 1, h(2), real)));
        assertFalse(SlashingService.isDoubleVote(att(33, 0, 1, h(1), Sha256Hash.ZERO_HASH),
                att(40, 0, 1, h(2), real)));
        assertFalse(SlashingService.isDoubleVote(att(33, 0, 1, h(1), null),
                att(40, 0, 1, h(2), null)));
    }

    @Test
    public void sameTargetEpochWithDifferentVoteDataIsADoubleVote() {
        // 2026-12-23 review item 4: two different signed votes for the same
        // target epoch/checkpoint are equivocation even at different slots.
        AttestationData a = att(33, 0, 1, h(1), h(1));
        AttestationData b = att(40, 0, 1, h(1), h(1));
        assertTrue(SlashingService.isDoubleVote(a, b));
    }

    @Test
    public void identicalVotesAreNotDoubleVote() {
        AttestationData a = att(10, 0, 0, h(1), h(1));
        AttestationData b = att(10, 0, 0, h(1), h(1));
        assertFalse(SlashingService.isDoubleVote(a, b));
    }

    @Test
    public void differentEpochVotesAreNotDoubleVote() {
        AttestationData a = att(33, 0, 1, h(1), h(1));
        AttestationData b = att(65, 1, 2, h(2), h(2));
        assertFalse(SlashingService.isDoubleVote(a, b));
    }

    // ---- Surround vote (C-2: strict containment, reorg-safe via sources) ----

    @Test
    public void surroundVoteIsDetectedStructurally() {
        // C-2 (2026-12-04): strict containment is the structural test. The
        // reorg-safe gate is the SOURCE check in isSurroundProof (sources must
        // be on incompatible branches), covered by FfgAccountableSafetyTest.
        AttestationData a = att(0, 0, 3, h(1), h(1));
        AttestationData b = att(33, 1, 2, h(2), h(2));
        assertTrue(SlashingService.isSurroundVote(a, b));
        assertTrue(SlashingService.isSurroundVote(b, a));
    }

    @Test
    public void nonSurroundVoteNotDetected() {
        AttestationData a = att(0, 0, 1, h(1), h(1));
        AttestationData b = att(33, 0, 2, h(2), h(2));
        assertFalse(SlashingService.isSurroundVote(a, b));
    }

    // ---- 2.2: effective-balance cap bounds per-validator influence ----

    @Test
    public void effectiveBalanceIsCapped() {
        assertEquals(StakeService.MIN_STAKE, StakeService.effectiveBalance(StakeService.MIN_STAKE));
        assertEquals(StakeService.MAX_EFFECTIVE_BALANCE,
                StakeService.effectiveBalance(StakeService.MIN_STAKE.multiply(BigInteger.valueOf(1000))));
        assertEquals(BigInteger.ZERO, StakeService.effectiveBalance(BigInteger.ZERO));
        assertEquals(BigInteger.ZERO, StakeService.effectiveBalance((BigInteger) null));
    }

    @Test
    public void churnLimitHasMinimumAndScales() {
        assertEquals(StakeService.MIN_PER_EPOCH_CHURN_LIMIT, StakeService.churnLimit(0));
        assertEquals(StakeService.MIN_PER_EPOCH_CHURN_LIMIT, StakeService.churnLimit(100));
        assertEquals(StakeService.MIN_PER_EPOCH_CHURN_LIMIT,
                StakeService.churnLimit(StakeService.CHURN_LIMIT_QUOTIENT - 1));
        assertEquals(5, StakeService.churnLimit(5L * StakeService.CHURN_LIMIT_QUOTIENT));
    }

    @Test
    public void proposerSelectionUsesCappedWeight() {
        // Two validators: one with 1000x stake, one with 1x. Capped effective
        // balance makes them equal, so both are selected over many slots.
        List<StakeRecord> validators = new ArrayList<>();
        validators.add(new StakeRecord(new byte[32], StakeService.MIN_STAKE.multiply(BigInteger.valueOf(1000)), null));
        validators.add(new StakeRecord(new byte[32], StakeService.MIN_STAKE, null));
        byte[] mix = Sha256Hash.of("mix".getBytes()).getBytes();

        int count0 = 0;
        int count1 = 0;
        for (long slot = 0; slot < 400; slot++) {
            long idx = SlotService.selectProposerForSlot(slot, validators, mix);
            assertTrue(idx == 0 || idx == 1, "index out of range: " + idx);
            if (idx == 0) {
                count0++;
            } else {
                count1++;
            }
        }
        // With equal effective weight, both must be selected a healthy share of
        // the time (a 1000:1 raw-weight scheme would give ~0 to validator 1).
        assertTrue(count0 > 100, "validator 0 too rarely selected: " + count0);
        assertTrue(count1 > 100, "validator 1 too rarely selected: " + count1);
    }

    @Test
    public void proposerSelectionDeterministic() {
        List<StakeRecord> validators = new ArrayList<>();
        validators.add(new StakeRecord(new byte[32], StakeService.MIN_STAKE, null));
        validators.add(new StakeRecord(new byte[32], StakeService.MIN_STAKE, null));
        byte[] mix = Sha256Hash.of("mix".getBytes()).getBytes();
        long a = SlotService.selectProposerForSlot(42, validators, mix);
        long b = SlotService.selectProposerForSlot(42, validators, mix);
        assertEquals(a, b);
    }

    @Test
    public void singleProposerElectionPinsTheFirstValidator() {
        List<StakeRecord> validators = new ArrayList<>();
        validators.add(new StakeRecord(new byte[32], StakeService.MIN_STAKE, null));
        validators.add(new StakeRecord(new byte[32], StakeService.MIN_STAKE, null));
        byte[] mix = Sha256Hash.of("mix".getBytes()).getBytes();
        boolean prev = SlotService.isSingleProposer();
        try {
            SlotService.setSingleProposer(true);
            // Chain-scoped single-proposer mode: EVERY slot is proposed by the
            // first snapshot validator (index 0), regardless of the mix/slot.
            for (long slot = 0; slot < 500; slot += 7) {
                assertEquals(0, SlotService.selectProposerForSlot(slot, validators, mix),
                        "single-proposer must pin every slot to validator 0");
            }
            // An empty set still selects no proposer.
            assertEquals(-1, SlotService.selectProposerForSlot(0, new ArrayList<>(), mix));
        } finally {
            SlotService.setSingleProposer(prev);
        }
    }

    // ---- 1.3: reorg-safe checkpoint invalidation ----

    @Test
    public void checkpointInvalidationReDerivesAtAndAboveEpoch() {
        CasperService c = new CasperService();
        CasperService.Checkpoint cp5 = c.ensureCheckpoint(5L, h(5));
        CasperService.Checkpoint cp6 = c.ensureCheckpoint(6L, h(6));
        assertSame(cp6, c.ensureCheckpoint(6L, h(6)), "checkpoint is cached");

        c.invalidateCheckpointsFrom(6L, null);

        assertNotSame(cp6, c.ensureCheckpoint(6L, h(6)), "epoch 6 re-derived after invalidation");
        assertSame(cp5, c.ensureCheckpoint(5L, h(5)), "epoch 5 (below floor) is preserved");
    }

    @Test
    public void checkpointInvalidationPreservesGenesis() {
        CasperService c = new CasperService();
        c.ensureCheckpoint(0L, h(0));
        assertTrue(c.isCheckpointFinalized(0));

        c.invalidateCheckpointsFrom(1L, null);

        assertTrue(c.isCheckpointFinalized(0), "genesis checkpoint survives invalidation");
    }

    @Test
    public void checkpointInvalidationNeverDropsFinalized() {
        // A finalized checkpoint is the immutable anchor. A sweep from a low
        // floor (e.g. epoch 1 after a fork reconciliation) must NOT drop it —
        // dropping it collapsed the anchor to genesis (justifiedEpoch flip).
        CasperService c = new CasperService();
        CasperService.Checkpoint cp10 = c.ensureCheckpoint(10L, h(10));
        cp10.finalized = true;

        c.invalidateCheckpointsFrom(1L, null);

        assertSame(cp10, c.ensureCheckpoint(10L, h(10)),
                "finalized checkpoint survives a low-floor invalidation");
        assertTrue(c.isCheckpointFinalized(10), "finalized flag preserved");
    }

    // ---- stall liveness: canonical-epoch fallback for attestation targets ----

    @Test
    public void highestCanonicalEpochIsEmptyWhenNoCheckpoints() {
        CasperService c = new CasperService();
        assertEquals(-1L, c.highestCanonicalEpoch(), "no canonical checkpoint yet");
    }

    @Test
    public void highestCanonicalEpochTracksCacheAndInvalidation() {
        CasperService c = new CasperService();
        c.ensureCheckpoint(4L, h(4));
        c.ensureCheckpoint(7L, h(7));
        assertEquals(7L, c.highestCanonicalEpoch(), "highest cached epoch wins");

        c.invalidateCheckpointsFrom(7L, null);
        assertEquals(4L, c.highestCanonicalEpoch(), "invalidated epoch no longer canonical");
    }

    // ---- invalid-sibling quarantine: fork choice must drop a block that
    //      failed reward verification (else the same unconfirmable winner is
    //      re-selected every tick and the confirmed chain wedges) ----

    @Test
    public void rejectedBlockIsQuarantined() {
        GhostService g = new GhostService();
        Sha256Hash bad = h(77);
        assertFalse(g.isRejected(bad), "not rejected before rejectBlock");
        g.rejectBlock(bad);
        assertTrue(g.isRejected(bad), "rejected after rejectBlock");
        g.rejectBlock(null);
        assertFalse(g.isRejected(h(78)), "unrelated blocks stay selectable");
    }

    // ---- deterministic store-derived attestation target ----

    @Test
    public void highestConfirmableEpochIsZeroCappedAndStoreSafe() {
        CasperService c = new CasperService();
        // No store / no derivable boundary: deterministic floor is genesis.
        assertEquals(0L, c.highestConfirmableEpoch(null, 5), "no store → epoch 0");
        assertEquals(0L, c.highestConfirmableEpoch(null, 0), "zero cap → epoch 0");
    }

    @Test
    public void canonicalCheckpointIsTheCachedHashOnly() {
        CasperService c = new CasperService();
        CasperService.Checkpoint cp = c.ensureCheckpoint(2L, h(2));
        assertTrue(c.isCanonicalCheckpoint(2L, cp.getBlockHash()));
        assertFalse(c.isCanonicalCheckpoint(2L, h(99)), "a different hash at the same epoch is not canonical");
        assertFalse(c.isCanonicalCheckpoint(3L, cp.getBlockHash()), "uncached epoch is not canonical");
    }

    // ---- Inclusion commitment: deterministic attestation root ----

    @Test
    public void attestationRootIsOrderIndependent() {
        AttestationData a = att(1, 0, 0, h(1), h(1));
        AttestationData b = att(2, 0, 0, h(2), h(2));

        List<AttestationData> ab = new ArrayList<>(List.of(a, b));
        List<AttestationData> ba = new ArrayList<>(List.of(b, a));

        assertEquals(CasperService.computeAttestationRoot(ab),
                CasperService.computeAttestationRoot(ba),
                "root must not depend on input order");
    }

    @Test
    public void attestationRootEmptyAndDistinct() {
        assertEquals(Sha256Hash.ZERO_HASH, CasperService.computeAttestationRoot(List.of()));
        assertEquals(Sha256Hash.ZERO_HASH, CasperService.computeAttestationRoot(null));

        AttestationData a = att(1, 0, 0, h(1), h(1));
        AttestationData b = att(2, 0, 0, h(2), h(2));
        assertFalse(CasperService.computeAttestationRoot(List.of(a))
                .equals(CasperService.computeAttestationRoot(List.of(b))),
                "different sets yield different roots");
    }

    @Test
    public void slotDataRoundTripsEmbeddedAttestations() throws Exception {
        SlotData sd = new SlotData(1, 0, 0, h(1));
        List<AttestationData> list = new ArrayList<>(List.of(att(2, 0, 0, h(2), h(2)),
                att(3, 0, 0, h(3), h(3))));
        sd.setAttestations(list);
        sd.setAttestationRoot(CasperService.computeAttestationRoot(list));

        byte[] json = net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(sd);
        SlotData back = net.bigtai.utils.Json.jsonmapper().readValue(json, SlotData.class);

        assertEquals(2, back.getAttestations().size(), "embedded attestations survive JSON round-trip");
        assertEquals(CasperService.computeAttestationRoot(back.getAttestations()),
                back.getAttestationRoot(), "root still matches after round-trip");
    }

    @Test
    public void attestationSignatureVerifiesAndDetectsTamper() {
        PQKey key = PQKey.createNew();
        AttestationData a = att(1, 0, 0, h(1), h(1));
        a.setValidatorPubkey(key.getPubKey());
        a.setSignature(key.sign(a.signingHash(net.bigtai.params.TestParams.get())).serialize());
        assertTrue(a.verifySignature(net.bigtai.params.TestParams.get()), "an ML-DSA-signed attestation must verify");

        // Tampered signature must fail (this is what verifyEmbeddedAttestations
        // and slashing-proof validation rely on).
        byte[] sig = a.getSignature().clone();
        sig[sig.length / 2] ^= 1;
        AttestationData b = att(1, 0, 0, h(1), h(1));
        b.setValidatorPubkey(key.getPubKey());
        b.setSignature(sig);
        assertFalse(b.verifySignature(net.bigtai.params.TestParams.get()), "a tampered signature must not verify");
        assertTrue(a.verifySignature(net.bigtai.params.TestParams.get()), "a cached forged verdict must not poison the genuine signature");
        assertFalse(b.verifySignature(net.bigtai.params.TestParams.get()), "a cached genuine verdict must not admit the forged signature");

        // Unsigned attestation must not verify.
        AttestationData c = att(1, 0, 0, h(1), h(1));
        c.setValidatorPubkey(key.getPubKey());
        assertFalse(c.verifySignature(net.bigtai.params.TestParams.get()), "an unsigned attestation must not verify");
    }

    // ---- Per-beacon attestation cap: bounded beacon size ----

    @Test
    public void attestationCapKeepsNewestAndIsDeterministic() {
        int cap = CasperService.MAX_ATTESTATIONS_PER_BEACON;
        List<AttestationData> many = new ArrayList<>();
        for (int i = 0; i < cap + 50; i++) {
            // Slots ascend with i; pubkey hex descends so the tie-break is
            // exercised within the same slot.
            AttestationData a = att(i, 0, i / 32, h(i), h(i));
            a.setValidatorPubkey(new byte[] {(byte) (cap - i), 1});
            many.add(a);
        }

        List<AttestationData> capped = CasperService.capAttestations(many);
        assertEquals(cap, capped.size(), "cap bounds the embedded set");
        long minSlot = capped.stream().mapToLong(AttestationData::getSlot).min().orElse(-1);
        assertEquals(50, minSlot, "the NEWEST slots are kept, oldest dropped");

        // Deterministic regardless of input order (the commitment root must
        // always match the embedded set).
        java.util.Collections.reverse(many);
        assertEquals(CasperService.computeAttestationRoot(capped),
                CasperService.computeAttestationRoot(CasperService.capAttestations(many)),
                "capped selection must be order-independent");
    }

    @Test
    public void attestationCapBelowLimitIsIdentity() {
        List<AttestationData> few = List.of(att(1, 0, 0, h(1), h(1)), att(2, 0, 0, h(2), h(2)));
        assertSame(few, CasperService.capAttestations(few), "under the cap the list passes through");
        assertNull(CasperService.capAttestations(null));
    }

    // ---- Finality lag: votes are never withheld, whatever the justified lag ----

    @Test
    public void finalityLaggingDetectsOnlyLargeTrail() {
        // Justified within LAG (8) of the chain epoch: not lagging.
        assertFalse(ValidatorDutyService.isFinalityLagging(895, 900));
        assertFalse(ValidatorDutyService.isFinalityLagging(892, 900));
        assertFalse(ValidatorDutyService.isFinalityLagging(0, 900), "genesis source is never lagging");
        // Trailing by more than LAG: lagging (but votes continue — see attest()).
        assertTrue(ValidatorDutyService.isFinalityLagging(891, 900));
        assertTrue(ValidatorDutyService.isFinalityLagging(365, 900));
    }

    // ---- Adoption decision: supermajority first, then deterministic fork order ----

    @Test
    public void decideAdoptCandidateSupermajorityWins() {
        // 2 of 3 validators: strict majority AND supermajority of total.
        assertTrue(GhostService.decideAdopt(2, 1, 3, false),
                "candidate supermajority adopts even when fork order disagrees");
        assertTrue(GhostService.decideAdopt(3, 0, 3, false));
    }

    @Test
    public void decideAdoptCurrentSupermajorityKeeps() {
        assertFalse(GhostService.decideAdopt(1, 2, 3, true),
                "current supermajority keeps the branch even when fork order prefers the candidate");
        assertFalse(GhostService.decideAdopt(0, 3, 3, true));
    }

    @Test
    public void decideAdoptTieUsesForkOrder() {
        // The permanent-deadlock case: equal tallies, neither side supermajority.
        assertTrue(GhostService.decideAdopt(1, 1, 3, true),
                "tie + fork order prefers candidate → adopt (converges the mesh)");
        assertFalse(GhostService.decideAdopt(1, 1, 3, false),
                "tie + fork order prefers current → keep");
        assertTrue(GhostService.decideAdopt(0, 0, 3, true),
                "empty tie still follows fork order");
        assertFalse(GhostService.decideAdopt(0, 0, 3, false));
    }

    @Test
    public void decideAdoptNoSupermajorityUsesForkOrder() {
        // cand has more votes but neither side is a supermajority of 3
        // (1*2 = 2 <= 3): fork order decides, not the raw count.
        assertTrue(GhostService.decideAdopt(1, 0, 3, true));
        assertFalse(GhostService.decideAdopt(1, 0, 3, false));
        // 2 of 3 IS a supermajority of 3 (2*2=4 > 3): order is overridden.
        assertTrue(GhostService.decideAdopt(2, 0, 3, false));
        assertFalse(GhostService.decideAdopt(0, 2, 3, true));
    }

    // ---- Fork-sibling order: walk to the split, higher first-divergent hash wins ----

    /** Minimal reward-chain fixture: g -> a1 -> a2, g -> b1 (sibling split at g). */
    private static java.util.function.Function<Sha256Hash, Long> lengths(
            java.util.Map<Sha256Hash, Long> m) {
        return m::get;
    }

    private static java.util.function.Function<Sha256Hash, Sha256Hash> prevs(
            java.util.Map<Sha256Hash, Sha256Hash> m) {
        return m::get;
    }

    @Test
    public void findForkPointReturnsSplitAndSiblings() {
        java.util.Map<Sha256Hash, Long> cl = new java.util.HashMap<>();
        java.util.Map<Sha256Hash, Sha256Hash> prev = new java.util.HashMap<>();
        cl.put(h(0), 0L);
        cl.put(h(1), 1L); // a1
        cl.put(h(2), 2L); // a2 (current tip)
        cl.put(h(3), 1L); // b1 (candidate tip)
        prev.put(h(1), h(0));
        prev.put(h(2), h(1));
        prev.put(h(3), h(0));

        GhostService.ForkPoint fp = GhostService.findForkPoint(h(2), h(3), lengths(cl), prevs(prev),
                GhostService.FORK_POINT_MAX_STEPS);
        assertNotNull(fp, "diverging tips must yield a fork point");
        assertEquals(h(0), fp.split, "split is the common ancestor");
        assertEquals(h(1), fp.currentSibling, "current branch's first block after the split");
        assertEquals(h(3), fp.candidateSibling, "candidate branch's first block after the split");
    }

    @Test
    public void findForkPointIsAntisymmetric() {
        java.util.Map<Sha256Hash, Long> cl = new java.util.HashMap<>();
        java.util.Map<Sha256Hash, Sha256Hash> prev = new java.util.HashMap<>();
        cl.put(h(0), 0L);
        cl.put(h(1), 1L);
        cl.put(h(2), 2L);
        cl.put(h(3), 1L);
        prev.put(h(1), h(0));
        prev.put(h(2), h(1));
        prev.put(h(3), h(0));

        GhostService.ForkPoint ab = GhostService.findForkPoint(h(2), h(3), lengths(cl), prevs(prev),
                GhostService.FORK_POINT_MAX_STEPS);
        GhostService.ForkPoint ba = GhostService.findForkPoint(h(3), h(2), lengths(cl), prevs(prev),
                GhostService.FORK_POINT_MAX_STEPS);
        assertNotNull(ab);
        assertNotNull(ba);
        assertEquals(ab.split, ba.split, "same split from either direction");
        assertEquals(ab.currentSibling, ba.candidateSibling, "sibling roles swap under antisymmetry");
        assertEquals(ab.candidateSibling, ba.currentSibling);
    }

    @Test
    public void findForkPointNullWhenEqualOrAncestor() {
        java.util.Map<Sha256Hash, Long> cl = new java.util.HashMap<>();
        java.util.Map<Sha256Hash, Sha256Hash> prev = new java.util.HashMap<>();
        cl.put(h(0), 0L);
        cl.put(h(1), 1L);
        cl.put(h(2), 2L);
        prev.put(h(1), h(0));
        prev.put(h(2), h(1));

        assertNull(GhostService.findForkPoint(h(2), h(2), lengths(cl), prevs(prev),
                GhostService.FORK_POINT_MAX_STEPS), "equal tips are not a fork");
        assertNull(GhostService.findForkPoint(h(2), h(1), lengths(cl), prevs(prev),
                GhostService.FORK_POINT_MAX_STEPS), "ancestor relation is not a sibling fork");
        assertNull(GhostService.findForkPoint(h(1), h(2), lengths(cl), prevs(prev),
                GhostService.FORK_POINT_MAX_STEPS), "ancestor relation is not a sibling fork (reversed)");
        assertNull(GhostService.findForkPoint(null, h(1), lengths(cl), prevs(prev),
                GhostService.FORK_POINT_MAX_STEPS), "null tip yields no fork point");
    }

    @Test
    public void findForkPointNullWhenUnknownOrBeyondBound() {
        java.util.Map<Sha256Hash, Long> cl = new java.util.HashMap<>();
        java.util.Map<Sha256Hash, Sha256Hash> prev = new java.util.HashMap<>();
        cl.put(h(0), 0L);
        cl.put(h(1), 1L);
        prev.put(h(1), h(0));

        // Unknown tip (no chainlength row).
        assertNull(GhostService.findForkPoint(h(1), h(99), lengths(cl), prevs(prev),
                GhostService.FORK_POINT_MAX_STEPS), "unknown candidate yields no fork point");

        // Walk bound: equalize needs 10 steps but bound is 5.
        java.util.Map<Sha256Hash, Long> cl2 = new java.util.HashMap<>();
        java.util.Map<Sha256Hash, Sha256Hash> prev2 = new java.util.HashMap<>();
        cl2.put(h(0), 0L);
        for (int i = 1; i <= 10; i++) {
            cl2.put(h(i), (long) i);
            prev2.put(h(i), h(i - 1));
        }
        assertNull(GhostService.findForkPoint(h(10), h(0), lengths(cl2), prevs(prev2), 5),
                "beyond the step bound the walk must not report a split");
    }
}
