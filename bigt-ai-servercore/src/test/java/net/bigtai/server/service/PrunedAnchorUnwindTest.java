package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeBond;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * Branch-state unwind must replay from persisted branch facts; a physically
 * pruned surviving anchor body cannot change the validator/tranche result.
 */
class PrunedAnchorUnwindTest {

    @Test
    void unwindingASiblingBeaconKeepsTheCurrentDepositWhenTheAnchorIsPruned() throws Exception {
        NetworkParameters params = new TestParams();
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);

        PQKey key = PQKey.createNew();
        Block stake = BranchFactTestSupport.stakeBlock(params, genesis, key, StakeService.MIN_STAKE, 1);
        store.putBlock(stake, 1L, true);
        long anchorChainlength = 4L * params.getSlotsPerEpoch();
        Block anchor = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(),
                anchorChainlength, List.of(stake.getHash()));
        store.putBlock(anchor, anchorChainlength, true);
        BranchFactTestSupport.recordConfirmed(anchor, List.of(stake), store.proxy());

        StakeRecord current = new StakeRecord(key.getPubKey(), StakeService.MIN_STAKE,
                key.getPubKeyHash());
        current.setBlockHash(stake.getHash());
        current.setTxHash(stake.getTransactions().get(0).getHash());
        current.setActivatedEpoch(0);
        store.deposits.put(BranchTestStore.hex(key.getPubKey()), current);
        store.bonds.put(stake.getHash() + ":" + stake.getTransactions().get(0).getHash() + ":0",
                new StakeBond(stake.getHash(), stake.getTransactions().get(0).getHash(), 0,
                        key.getPubKey(), StakeService.MIN_STAKE, 0));

        // Physically prune the surviving anchor body; only its branch fact and
        // reward position remain.
        store.blocks.remove(anchor.getHash());
        store.pruned.add(anchor.getHash());
        store.maxConfirmedReward = new TXReward(anchor.getHash(), true, false,
                genesis.getHash(), Sha256Hash.ZERO_HASH, anchorChainlength);

        Block removed = BranchFactTestSupport.beacon(params, anchor, anchor.getHash(),
                anchorChainlength + 1, List.of());
        String beaconHex = BranchTestStore.hex(removed.getHash().getBytes());
        String pubHex = BranchTestStore.hex(key.getPubKey());
        store.pos.put(BranchTestStore.key(StakeService.WITHDRAW_SERVICE,
                        "wrel_" + beaconHex + "_" + pubHex),
                ("v2|1|" + removed.getHash() + "|-|" + pubHex + "|0|-|0|-1|false|false|false|-|-")
                        .getBytes(StandardCharsets.UTF_8));

        StakeService service = new StakeService();
        java.lang.reflect.Field f = StakeService.class.getDeclaredField("networkParameters");
        f.setAccessible(true);
        f.set(service, params);
        service.reconcileUnwoundBranchStakeState(List.of(removed), store.proxy());

        StakeRecord restored = store.getStakeDeposit(key.getPubKey());
        assertNotNull(restored, "a pruned anchor body must not make the fold look empty");
        assertEquals(0, restored.getAmount().compareTo(StakeService.MIN_STAKE));
        assertEquals(stake.getHash(), restored.getBlockHash());
        assertNotNull(store.getStakeBondByOutput(stake.getHash(),
                stake.getTransactions().get(0).getHash(), 0),
                "the surviving generation bond must not be deleted");
    }
}
