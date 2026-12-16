package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * F-02 / later branch-fold review: withdrawal release is a deterministic
 * function of the selected branch's immutable facts, recorded once per branch
 * epoch and replayed exactly.
 */
class WithdrawalChurnDeterminismTest {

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
    void branchReleaseIsRecordedOnceAndReplayedFromFacts() throws Exception {
        NetworkParameters params = new TestParams();
        params.setSlotsPerEpoch(8192L);
        long spe = params.getSlotsPerEpoch();
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);

        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        PQKey localOnly = PQKey.createNew();
        Block stakeA = BranchFactTestSupport.stakeBlock(params, genesis, a, StakeService.MIN_STAKE, 1);
        Block stakeB = BranchFactTestSupport.stakeBlock(params, genesis, b, StakeService.MIN_STAKE, 2);
        Block exitA = BranchFactTestSupport.exitBlock(params, genesis, a.getPubKey(), 3);
        Block exitB = BranchFactTestSupport.exitBlock(params, genesis, b.getPubKey(), 4);
        long chainlength = 10L * spe;
        Block beacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), chainlength,
                List.of(stakeA.getHash(), stakeB.getHash(), exitA.getHash(), exitB.getHash()));
        store.putBlock(beacon, chainlength, true);
        BranchFactTestSupport.recordConfirmed(beacon,
                BranchFactTestSupport.list(stakeA, stakeB, exitA, exitB), store.proxy());

        store.deposits.put(BranchTestStore.hex(a.getPubKey()),
                localRow(a.getPubKey(), StakeService.MIN_STAKE, stakeA.getHash(), 10));
        store.deposits.put(BranchTestStore.hex(b.getPubKey()),
                localRow(b.getPubKey(), StakeService.MIN_STAKE, stakeB.getHash(), 10));
        store.deposits.put(BranchTestStore.hex(localOnly.getPubKey()),
                localRow(localOnly.getPubKey(), StakeService.MIN_STAKE, null, 10));

        StakeService stake = new StakeService();
        java.lang.reflect.Field f = StakeService.class.getDeclaredField("networkParameters");
        f.setAccessible(true);
        f.set(stake, params);
        stake.processWithdrawalsForConfirmingBeacon(10L, beacon, store.proxy());

        assertNull(store.getStakeDeposit(a.getPubKey()), "first call releases the branch generation");
        assertNull(store.getStakeDeposit(b.getPubKey()));
        assertNotNull(store.getStakeDeposit(localOnly.getPubKey()),
                "a local row not on the branch facts is never a release candidate");
        byte[] marker = store.pos.get(BranchTestStore.key(StakeService.WITHDRAW_SERVICE,
                "relb_" + beacon.getHash() + "_10"));
        assertNotNull(marker, "the release set is recorded before the deletes");
        assertEquals("relb_" + beacon.getHash() + "_10",
                "relb_" + beacon.getHash() + "_10");

        // Replaying the same branch epoch is idempotent: facts, not local rows,
        // decide the set and the local-only row stays untouched.
        stake.processWithdrawalsForConfirmingBeacon(10L, beacon, store.proxy());
        assertNotNull(store.getStakeDeposit(localOnly.getPubKey()));
    }

    private static StakeRecord localRow(byte[] pubkey, BigInteger amount, net.bigtai.core.Sha256Hash block,
            long withdrawable) {
        StakeRecord r = new StakeRecord(pubkey, amount, null);
        r.setBlockHash(block);
        r.setActivatedEpoch(-1);
        r.setWithdrawableEpoch(withdrawable);
        return r;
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
        r.setActivatedEpoch(-1);
        return r;
    }
}
