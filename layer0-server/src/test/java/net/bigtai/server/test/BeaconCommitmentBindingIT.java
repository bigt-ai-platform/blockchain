package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.base.ServiceBaseCheck;

/**
 * C-9 (2026-11-30 review): the proposer signature must cover the WHOLE beacon,
 * not only the compact SlotData message hash.
 *
 * <p>
 * The old signature covered {@code SlotData.getMessageHash()} — slot, epoch,
 * proposer, parent, fee pool and attestation root. The header time and the
 * {@code RewardInfo} (the referenced block set, the reward parent and the
 * chainlength) were NOT authenticated: a relayer could rewrite either of them
 * and the signature still verified.
 *
 * <p>
 * The fixture builds a real, producer-signed beacon chain, then mutates one
 * field of the head (as a relayer could) and re-hashes the transaction and the
 * block. The beacon must no longer verify: the proposer signed a different
 * commitment.
 */
public class BeaconCommitmentBindingIT extends AbstractIntegrationTest {

    @org.springframework.beans.factory.annotation.Autowired
    private StakeService stakeService;

    @Override
    @BeforeEach
    public void setUp() throws Exception {
        super.setUp();
        ghostService.restoreState();
        casperService.restoreState();
        rewardService.resetSlots();
        List<PQKey> validators = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            PQKey k = PQKey.createNew();
            validators.add(k);
            store.saveStakeDeposit(new StakeRecord(k.getPubKey(), StakeService.MIN_STAKE, k.getPubKeyHash()));
            stakeService.activateValidator(k.getPubKey(), 0, store);
        }
        rewardService.ensureTestProposer(store);
    }

    /** Byte-for-byte copy of a stored block, as a peer/relayer would re-encode it. */
    private Block copy(Block block) {
        return networkParameters.getDefaultSerializer().makeBlock(block.unsafeBitcoinSerialize());
    }

    private Block buildBeacon(Block prev) throws Exception {
        Block b = makeRewardBlock(prev.getHash(), prev.getHash(), prev.getHash());
        assertTrue(b != null, "precondition: the producer must build a beacon");
        return b;
    }

    private ServiceBaseCheck checker() {
        return new ServiceBaseCheck(serverConfiguration, networkParameters, cacheBlockService, jsonmapper);
    }

    @Test
    public void changingTheTimeOrRewardBlocksInvalidatesTheProposerSignature() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Block first = buildBeacon(genesis);
        Block head = buildBeacon(first);

        ServiceBaseCheck checker = checker();
        assertTrue(checker.verifyBeaconSlotData(head, store),
                "precondition: the untouched producer-signed beacon must verify");

        // A relayer changes the header time. The tx/block is re-hashed exactly
        // as a relayer would, so only the signature can catch it.
        Block timeTampered = copy(head);
        timeTampered.setTime(head.getTimeSeconds() + 1);
        timeTampered.invalidateTransactionHashes();
        assertFalse(checker.verifyBeaconSlotData(timeTampered, store),
                "C-9: changing the beacon's time must invalidate its proposer signature");

        // A relayer changes the set of referenced blocks in RewardInfo and
        // re-encodes/re-hashes the reward transaction.
        Block blocksTampered = copy(head);
        Transaction rewardTx = blocksTampered.getTransactions().get(0);
        RewardInfo ri = new RewardInfo().parseChecked(rewardTx.getData());
        ri.getBlocks().add(Sha256Hash.of("c9-extra-reward-reference".getBytes()));
        rewardTx.setData(ri.toByteArray());
        blocksTampered.invalidateTransactionHashes();
        assertFalse(checker.verifyBeaconSlotData(blocksTampered, store),
                "C-9: changing RewardInfo.blocks must invalidate its proposer signature");
    }

    /**
     * The two non-signature bindings C-9 adds are independent of the
     * commitment: even a beacon the proposer DID sign is invalid when its time
     * is outside the declared slot's window, or when its SlotData names a
     * different parent than the block.
     */
    @Test
    public void anOutOfWindowTimeOrAForeignParentIsRejectedEvenWhenResigned() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Block first = buildBeacon(genesis);
        Block head = buildBeacon(first);
        ServiceBaseCheck checker = checker();

        Block shifted = copy(head);
        shifted.setTime(head.getTimeSeconds() + 3600);
        net.bigtai.core.SlotData shiftedSd = net.bigtai.core.SlotDataCodec.of(shifted);
        signSlotData(shifted, shiftedSd, RewardService.TEST_PROPOSER);
        assertFalse(checker.verifyBeaconSlotData(shifted, store),
                "C-9: a signed beacon whose time is outside the declared slot's window must be invalid");

        Block reParented = copy(head);
        net.bigtai.core.SlotData reParentedSd = net.bigtai.core.SlotDataCodec.of(reParented);
        reParentedSd.setParentHash(Sha256Hash.of("c9-another-parent".getBytes()));
        signSlotData(reParented, reParentedSd, RewardService.TEST_PROPOSER);
        assertFalse(checker.verifyBeaconSlotData(reParented, store),
                "C-9: a signed beacon whose SlotData parent hash differs from the block must be invalid");
    }
}
