package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.BeaconCommitment;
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
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.StakeService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * M9 of {@code plan/l0-consensus-review-2026-12-01.md}.
 *
 * <p>The genesis-validator fallback authenticated a beacon whenever the
 * ancestry-derived active set was empty. It filtered only {@code refundLock}
 * rows: a seed that had been SLASHED or had EXITED on the very branch being
 * extended was still accepted as a bootstrap proposer. The fallback must use
 * the branch ledgers/ancestry, exactly like the active-set read does.
 */
class GenesisFallbackBranchSlashExitTest {

    @Test
    void aSeedSlashedOnTheAnchorBranchCannotAuthenticateABootstrapBeacon() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block anchor = beacon(genesis, 3, genesis.getHash(), "anchor");

        PQKey seedKey = PQKey.createNew();
        StakeRecord seed = new StakeRecord(seedKey.getPubKey(), StakeService.MIN_STAKE, seedKey.getPubKeyHash());
        seed.setBlockHash(null);
        seed.setActivatedEpoch(0);

        String prefix = Utils.HEX.encode(seedKey.getPubKey()) + ":";
        Map<String, byte[]> slashLedger = new HashMap<>();
        // The slash itself was confirmed by the ANCHOR beacon, so it is a
        // chain fact on this exact branch.
        slashLedger.put(prefix + anchor.getHash(), "0".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(anchor.getHash())).thenReturn(anchor);
        when(store.getRewardChainLength(anchor.getHash())).thenReturn(0L);
        when(store.getRewardConfirmed(any())).thenReturn(false);
        when(store.getActiveStakeDepositsOnAncestry(anyLong(), any())).thenReturn(new ArrayList<>());
        when(store.getAllStakeDeposits()).thenReturn(new ArrayList<>(List.of(seed)));
        when(store.getStakeDeposit(seedKey.getPubKey())).thenReturn(seed);
        when(store.getPosStateByServicePrefix(eq(StakeService.SLASH_LEDGER_SERVICE), eq(prefix)))
                .thenReturn(slashLedger);
        when(store.getPosStateByServicePrefix(eq(StakeService.EXIT_LEDGER_SERVICE), eq(prefix)))
                .thenReturn(new HashMap<>());

        Block candidate = beacon(anchor, 4, genesis.getHash(), "candidate", seedKey);

        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params,
                mock(CacheBlockService.class), Json.jsonmapper());
        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.server.data.TransientCheckException.class,
                () -> check.verifyProposerSignature(candidate, store),
                "M9/VAL-N8: an unreadable finalized ancestry must defer; "
                        + "a slashed seed is still never authenticated");
    }

    /** A minimal beacon carrying RewardInfo + a signed SlotData. */
    private Block beacon(Block parent, long slot, Sha256Hash dagParent, String tag) throws Exception {
        return beacon(parent, slot, dagParent, tag, null);
    }

    private Block beacon(Block parent, long slot, Sha256Hash dagParent, String tag, PQKey signer) throws Exception {
        NetworkParameters params = TestParams.get();
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(parent.getHeight() + 1);
        block.setTime(parent.getTimeSeconds() + tag.length());

        RewardInfo ri = new RewardInfo();
        ri.setChainlength(1);
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new java.util.HashSet<>());
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        block.addTransaction(rtx);

        SlotData sd = new SlotData(slot, params.getEpochForSlot(slot), 0, dagParent);
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        Transaction slotTx = SlotDataCodec.toTransaction(params, sd);
        block.addTransaction(slotTx);
        if (signer != null) {
            sd.setProposerSignature(new byte[0]);
            sd.setProposerReveal(net.bigtai.server.service.RandaoService
                    .bootstrapProposerReveal(signer.getPubKey(), sd.getSlot()));
            sd.setProposerSignature(signer.sign(BeaconCommitment.compute(block, sd)).serialize());
        } else {
            sd.setProposerSignature(new byte[] { 0x01 });
        }
        slotTx.setData(SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        block.invalidateTransactionHashes();
        return block;
    }
}
