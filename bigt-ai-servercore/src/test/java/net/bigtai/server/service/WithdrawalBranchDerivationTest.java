package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * Withdrawal release derives solely from the confirming beacon's branch facts:
 * a local row with a stale exit epoch is not a candidate, and a slashing
 * refund lock is released only from its recorded branch slash outcome.
 */
class WithdrawalBranchDerivationTest {

    private static StakeService service(NetworkParameters params) throws Exception {
        StakeService service = new StakeService();
        Field f = StakeService.class.getDeclaredField("networkParameters");
        f.setAccessible(true);
        f.set(service, params);
        return service;
    }

    @Test
    void anEventConfirmedOnlyOffTheFinalizedBranchDoesNotRelease() throws Exception {
        NetworkParameters params = TestParams.get();
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);
        Block beacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(),
                4L * params.getSlotsPerEpoch(), List.of());
        store.putBlock(beacon, 4L * params.getSlotsPerEpoch(), true);
        BranchFactTestSupport.recordConfirmed(beacon, List.of(), store.proxy());

        StakeRecord row = new StakeRecord(new byte[] { 1, 2, 3, 4 },
                StakeService.MIN_STAKE, null);
        row.setWithdrawableEpoch(5);
        row.setActivatedEpoch(0);
        store.deposits.put(BranchTestStore.hex(row.getPubkey()), row);

        service(params).processWithdrawalsForConfirmingBeacon(5L, beacon, store.proxy());

        assertNotNull(store.getStakeDeposit(row.getPubkey()),
                "a local row with no branch exit fact must not be released");
    }

    @Test
    void aHighSafeEpochWithNoWithdrawalsDoesNoPerEpochWork() throws Exception {
        NetworkParameters params = TestParams.get();
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);
        Block beacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(),
                4L * params.getSlotsPerEpoch(), List.of());
        store.putBlock(beacon, 4L * params.getSlotsPerEpoch(), true);
        BranchFactTestSupport.recordConfirmed(beacon, List.of(), store.proxy());

        StakeRecord row = new StakeRecord(new byte[] { 9, 9, 9 },
                StakeService.MIN_STAKE, null);
        row.setWithdrawableEpoch(5);
        row.setActivatedEpoch(0);
        store.deposits.put(BranchTestStore.hex(row.getPubkey()), row);

        service(params).processWithdrawalsThrough(1_000_000L, null, beacon, store.proxy());

        assertNotNull(store.getStakeDeposit(row.getPubkey()),
                "a local row with no branch exit fact must not be released");
        String expected = "withdraw/relb_" + beacon.getHash() + "_1000000";
        long markers = store.pos.keySet().stream()
                .filter(key -> key.startsWith("withdraw/relb_"))
                .count();
        org.junit.jupiter.api.Assertions.assertEquals(1L, markers,
                "only the requested epoch is recorded, not every intermediate epoch");
        assertNotNull(store.pos.get(expected),
                "the requested epoch still records its deterministic empty release set");
    }

    @Test
    void aRefundLockIsReleasedFromTheBranchSlashOutcome() throws Exception {
        NetworkParameters params = TestParams.get();
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);
        Block beacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(),
                4L * params.getSlotsPerEpoch(), List.of());
        store.putBlock(beacon, 4L * params.getSlotsPerEpoch(), true);
        BranchFactTestSupport.recordConfirmed(beacon, List.of(), store.proxy());

        byte[] validator = new byte[] { 7, 7, 7 };
        Sha256Hash slashBlock = Sha256Hash.of("branch-slash".getBytes(StandardCharsets.UTF_8));
        Sha256Hash mintTx = Sha256Hash.of("branch-refund-mint".getBytes(StandardCharsets.UTF_8));
        String key = BranchTestStore.key("slashout",
                BranchTestStore.hex(beacon.getHash().getBytes()) + "|" + slashBlock);
        String outcome = String.join("|",
                "applied", BranchTestStore.hex(validator), "-", "1000", "-", "0", "3",
                "false", "true", "-", "1000", "250", "true", "10", "10", "3", "750", "7",
                mintTx.toString(), slashBlock.toString()) + "|";
        store.pos.put(key, outcome.getBytes(StandardCharsets.UTF_8));

        StakeRecord localLock = new StakeRecord(mintTx.getBytes(), BigInteger.valueOf(750), null);
        localLock.setRefundLock(true);
        localLock.setWithdrawableEpoch(3);
        store.deposits.put(BranchTestStore.hex(localLock.getPubkey()), localLock);

        service(params).processWithdrawalsForConfirmingBeacon(5L, beacon, store.proxy());

        assertNull(store.getStakeDeposit(localLock.getPubkey()),
                "the branch-scoped slash outcome releases its refund lock");
    }
}
