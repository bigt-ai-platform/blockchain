package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.L0ConsensusFixGate;
import net.bigtai.store.BlockStoreInterface;

/**
 * A5: with every 2026-11-29 gate UNSET, the legacy verdict is unchanged. This is
 * the regression lock that lets the new rules ship disabled: replay of
 * pre-activation history must stay byte-identical.
 */
class GateEquivalenceTest {

    @BeforeEach
    @AfterEach
    void clearAllNewGates() {
        System.clearProperty(L0ConsensusFixGate.STRICT_FINALITY_EPOCH_PROPERTY);
        System.clearProperty(L0ConsensusFixGate.ELECTION_SNAPSHOT_EPOCH_PROPERTY);
        System.clearProperty(L0ConsensusFixGate.WITHDRAWAL_EPOCH_PROPERTY);
        System.clearProperty(L0ConsensusFixGate.INACTIVITY_LEAK_EPOCH_PROPERTY);
        System.clearProperty(L0ConsensusFixGate.BOOTSTRAP_WINDOW_EPOCH_PROPERTY);
    }

    @Test
    void unsetGatesAreInertAtEveryEpoch() {
        for (long epoch = 0; epoch < 1_000; epoch += 97) {
            assertFalse(L0ConsensusFixGate.strictFinalityActive(epoch));
            assertFalse(L0ConsensusFixGate.electionSnapshotActive(epoch));
            assertFalse(L0ConsensusFixGate.withdrawalEpochActive(epoch));
            assertFalse(L0ConsensusFixGate.inactivityLeakActive(epoch));
            assertFalse(L0ConsensusFixGate.bootstrapWindowActive(epoch));
        }
    }

    @Test
    void legacyTwoOfThreeStillJustifiesUntilStrictFinalityIsActivated() {
        // This is the deployed arithmetic: floor(2T/3) compared with >=.
        assertTrue(CasperService.isSupermajority(BigInteger.valueOf(2), BigInteger.valueOf(3), false),
                "legacy (2 of 3) must still justify when G1 is unset");
        assertTrue(CasperService.isSupermajority(BigInteger.valueOf(66), BigInteger.valueOf(100), false));

        System.setProperty(L0ConsensusFixGate.STRICT_FINALITY_EPOCH_PROPERTY, "50");
        assertTrue(CasperService.isSupermajority(BigInteger.valueOf(2), BigInteger.valueOf(3),
                L0ConsensusFixGate.strictFinalityActive(49)),
                "below activation the legacy rule is still used");
        assertFalse(CasperService.isSupermajority(BigInteger.valueOf(2), BigInteger.valueOf(3),
                L0ConsensusFixGate.strictFinalityActive(50)));
    }

    @Test
    void leakIsInertWhenTheGateIsUnset() throws Exception {
        assertFalse(L0ConsensusFixGate.inactivityLeakActive(1_000_000));
        CasperService casper = new CasperService();
        // Any store access would throw: the gate check must short-circuit first.
        BlockStoreInterface exploding = (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    throw new AssertionError("gate-off leak touched the store: " + method.getName());
                });
        Block genesis = UtilGeneseBlock.createGenesis(TestParams.get());
        casper.applyInactivityLeak(1_000_000, genesis, exploding);
    }

    @Test
    void withdrawalsKeepTheLegacyPerCallTrancheBehaviour() throws Exception {
        assertFalse(L0ConsensusFixGate.withdrawalEpochActive(1_000_000));
        FakeStore store = new FakeStore();
        for (int i = 1; i <= 8; i++) {
            store.deposits.add(record(i));
        }
        StakeService stake = new StakeService();
        set(stake, "networkParameters", TestParams.get());

        stake.processWithdrawals(10, store.proxy());
        assertEquals(4, store.deposits.size());
        stake.processWithdrawals(10, store.proxy());
        assertEquals(0, store.deposits.size(),
                "gate-off keeps releasing a fresh churn tranche on every call");
        assertNull(store.pos.get(StakeService.WITHDRAW_SERVICE + "/rel_10"),
                "the per-epoch marker is only written under G3");
    }

    private static StakeRecord record(int pubkey) {
        StakeRecord r = new StakeRecord(new byte[] { (byte) pubkey }, BigInteger.valueOf(100), null);
        r.setActivatedEpoch(-1); // keeps the stale-deposit reconciliation out of this test
        r.setWithdrawableEpoch(1);
        return r;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static final class FakeStore implements java.lang.reflect.InvocationHandler {
        final List<StakeRecord> deposits = new ArrayList<>();
        final Map<String, byte[]> pos = new HashMap<>();

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] arguments) {
            switch (method.getName()) {
                case "getAllStakeDeposits":
                    return new ArrayList<>(deposits);
                case "deleteStakeDeposit":
                    deposits.removeIf(d -> java.util.Arrays.equals(d.getPubkey(), (byte[]) arguments[0]));
                    return null;
                case "getPosState":
                    return pos.get(arguments[0] + "/" + arguments[1]);
                case "savePosState":
                    pos.put(arguments[0] + "/" + arguments[1], (byte[]) arguments[2]);
                    return null;
                case "deletePosState":
                    pos.remove(arguments[0] + "/" + arguments[1]);
                    return null;
                case "toString":
                    return "FakeStore";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == arguments[0];
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        }
    }
}
