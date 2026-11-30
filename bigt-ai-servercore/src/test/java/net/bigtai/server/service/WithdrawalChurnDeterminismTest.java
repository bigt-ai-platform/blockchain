package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.StakeRecord;
import net.bigtai.core.Utils;
import net.bigtai.server.service.base.L0ConsensusFixGate;
import net.bigtai.store.BlockStoreInterface;

/**
 * F-02 (2026-11-29 review): withdrawal churn was applied PER CALL, so one bulk
 * confirmation released one tranche while N single confirmations at the same
 * epoch released up to N. The release set must be a pure function of the chain
 * epoch, recorded once and replayed exactly.
 */
class WithdrawalChurnDeterminismTest {

    @AfterEach
    void clearGate() {
        System.clearProperty(L0ConsensusFixGate.WITHDRAWAL_EPOCH_PROPERTY);
    }

    @Test
    void releaseSetIsOrderedByWithdrawableEpochThenPubkey() {
        List<StakeRecord> all = List.of(
                record(0x03, 3, 5),
                record(0x01, 3, 5),
                record(0x02, 3, 5),
                record(0x04, 9, 5),
                record(0x05, -1, 5));
        List<StakeRecord> released = StakeService.deterministicWithdrawalSet(all, 10, 10);
        assertEquals(List.of("01", "02", "03", "04"), hexes(released));
    }

    @Test
    void releaseSetHonoursTheChurnCapAndEpoch() {
        List<StakeRecord> all = List.of(
                record(0x01, 1, 5),
                record(0x02, 2, 5),
                record(0x03, 11, 5)); // not yet withdrawable at epoch 10
        List<StakeRecord> released = StakeService.deterministicWithdrawalSet(all, 10, 1);
        assertEquals(List.of("01"), hexes(released));
        assertTrue(StakeService.deterministicWithdrawalSet(all, 10, 0).isEmpty());
    }

    @Test
    void recordedSetMakesReplayIdempotentAndPinsTheEpoch() throws Exception {
        System.setProperty(L0ConsensusFixGate.WITHDRAWAL_EPOCH_PROPERTY, "0");
        FakeStore store = new FakeStore();
        StakeRecord a = record(0x01, 5, 100);
        StakeRecord b = record(0x02, 5, 200);
        store.deposits.add(a);
        store.deposits.add(b);

        StakeService stake = new StakeService();
        stake.processWithdrawals(10, store.proxy());
        assertNull(store.byPubkey(0x01), "first call releases the deterministic set");
        assertNull(store.byPubkey(0x02));
        assertNotNull(store.pos.get(StakeService.WITHDRAW_SERVICE + "/rel_10"),
                "the release set is recorded before the deletes");

        // A record that becomes withdrawable later in the same epoch must WAIT:
        // the marker pins this epoch's release set.
        StakeRecord late = record(0x03, 5, 300);
        store.deposits.add(late);
        stake.processWithdrawals(10, store.proxy());
        assertNotNull(store.byPubkey(0x03), "a later call must not release a new tranche");
        assertEquals(1, store.deposits.size());

        // The next epoch computes a fresh set and releases the waiting record.
        stake.processWithdrawals(11, store.proxy());
        assertNull(store.byPubkey(0x03));
    }

    @Test
    void gateOffKeepsTheLegacyPerCallTrancheBehaviour() throws Exception {
        System.clearProperty(L0ConsensusFixGate.WITHDRAWAL_EPOCH_PROPERTY);
        FakeStore store = new FakeStore();
        for (int i = 1; i <= 8; i++) {
            store.deposits.add(record(i, 1, 100));
        }
        StakeService stake = new StakeService();
        // churnLimit(8) = 4: the legacy path releases one tranche per CALL.
        stake.processWithdrawals(10, store.proxy());
        assertEquals(4, store.deposits.size());
        stake.processWithdrawals(10, store.proxy());
        assertEquals(0, store.deposits.size(),
                "legacy gate-off behaviour releases another tranche on the second call");
        assertNull(store.pos.get(StakeService.WITHDRAW_SERVICE + "/rel_10"),
                "the per-epoch marker is only written under G3");
    }

    @Test
    void replayNeverDeletesASameAmountReDepositWhoseWithdrawableEpochIsInTheFuture() throws Exception {
        System.setProperty(L0ConsensusFixGate.WITHDRAWAL_EPOCH_PROPERTY, "0");
        FakeStore store = new FakeStore();
        store.deposits.add(record(0x01, 5, 100));
        StakeService stake = new StakeService();
        stake.processWithdrawals(10, store.proxy());
        assertNull(store.byPubkey(0x01));

        // Same key, same amount, but this new deposit only becomes withdrawable
        // at epoch 20. Matching on pubkey+amount alone would delete freed value.
        store.deposits.add(record(0x01, 20, 100));
        stake.processWithdrawals(10, store.proxy());
        assertNotNull(store.byPubkey(0x01),
                "a same-amount re-deposit with a future withdrawable epoch must survive replay");
        assertEquals(20, store.byPubkey(0x01).getWithdrawableEpoch());
    }

    @Test
    void replayNeverDeletesAReDepositWithADifferentAmount() throws Exception {
        System.setProperty(L0ConsensusFixGate.WITHDRAWAL_EPOCH_PROPERTY, "0");
        FakeStore store = new FakeStore();
        StakeRecord original = record(0x01, 5, 100);
        store.deposits.add(original);
        StakeService stake = new StakeService();
        stake.processWithdrawals(10, store.proxy());
        assertNull(store.byPubkey(0x01));

        // Same key returns with a different bonded amount before a retry of the
        // same epoch runs. The marker must not match it.
        store.deposits.add(record(0x01, 5, 999));
        stake.processWithdrawals(10, store.proxy());
        assertNotNull(store.byPubkey(0x01), "a stale marker cannot delete a new deposit");
    }

    private static List<String> hexes(List<StakeRecord> records) {
        List<String> out = new ArrayList<>();
        for (StakeRecord r : records) {
            out.add(Utils.HEX.encode(r.getPubkey()));
        }
        return out;
    }

    private static StakeRecord record(int pubkey, long withdrawableEpoch, long amount) {
        StakeRecord r = new StakeRecord(new byte[] { (byte) pubkey }, BigInteger.valueOf(amount), null);
        r.setWithdrawableEpoch(withdrawableEpoch);
        r.setActivatedEpoch(-1); // keeps the stale-deposit reconciliation out of this unit test
        return r;
    }

    private static final class FakeStore implements java.lang.reflect.InvocationHandler {
        final List<StakeRecord> deposits = new ArrayList<>();
        final Map<String, byte[]> pos = new HashMap<>();

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class }, this);
        }

        StakeRecord byPubkey(int pubkey) {
            return deposits.stream()
                    .filter(d -> Utils.HEX.encode(d.getPubkey()).equals(String.format("%02x", pubkey)))
                    .findFirst().orElse(null);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] arguments) {
            switch (method.getName()) {
                case "getAllStakeDeposits":
                    return new ArrayList<>(deposits);
                case "deleteStakeDeposit":
                    deposits.removeIf(d -> java.util.Arrays.equals(d.getPubkey(), (byte[]) arguments[0]));
                    return null;
                case "getStakeDeposit":
                    return byPubkey(((byte[]) arguments[0])[0] & 0xff);
                case "getPosState":
                    return pos.get(arguments[0] + "/" + arguments[1]);
                case "savePosState":
                    pos.put(arguments[0] + "/" + arguments[1], (byte[]) arguments[2]);
                    return null;
                case "deletePosState":
                    pos.remove(arguments[0] + "/" + arguments[1]);
                    return null;
                case "toString":
                    return "FakeStore(deposits=" + deposits.size() + ")";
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
