package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-23 decision 3: every beacon carries its elected proposer's mandatory
 * RANDAO reveal, bound to the commitment in the validator's stake record, and
 * every beacon in the fixed chain-axis boundary window contributes one reveal
 * to the election seed independent of attestation inclusion.
 */
class RandaoProposerRevealTest {

    private TestParams params;
    private PQKey validator;
    private long S;

    @BeforeEach
    void setUp() {
        params = new TestParams();
        S = params.getSlotsPerEpoch();
        validator = PQKey.createNew();
        net.bigtai.core.ValidatorPubkeyIndex.register(validator.getPubKey());
    }

    @Test
    void committedRevealMatchesOnlyItsStakeCommitment() {
        byte[] commitment = RandaoService.proposerCommitment(validator);
        assertNotNull(commitment);
        assertEquals(32, commitment.length);
        StakeRecord record = new StakeRecord(validator.getPubKey(), BigInteger.TEN,
                validator.getPubKeyHash());
        record.setRandaoCommitment(commitment);

        byte[] reveal = RandaoService.proposerRevealForProposal(record, validator, 17L, null);
        assertNotNull(reveal, "the validator key reveals the committed preimage");
        assertTrue(RandaoService.proposerRevealMatches(reveal, commitment, validator.getPubKey()));

        SlotData good = new SlotData(17L, 0L, 0L, Sha256Hash.ZERO_HASH);
        good.setProposerReveal(reveal);
        assertTrue(RandaoService.verifyProposerReveal(record, good, null));

        SlotData missing = new SlotData(17L, 0L, 0L, Sha256Hash.ZERO_HASH);
        assertFalse(RandaoService.verifyProposerReveal(record, missing, null),
                "a committed validator may never omit its mandatory reveal");

        SlotData wrong = new SlotData(17L, 0L, 0L, Sha256Hash.ZERO_HASH);
        wrong.setProposerReveal(Sha256Hash.of("wrong".getBytes(StandardCharsets.UTF_8)).getBytes());
        assertFalse(RandaoService.verifyProposerReveal(record, wrong, null),
                "a reveal that is not the commitment preimage is invalid");

        assertNull(RandaoService.proposerRevealForProposal(record, PQKey.createNew(), 17L, null),
                "a different key cannot satisfy the elected validator's commitment");
    }

    @Test
    void uncommittedBootstrapSeedHasAStrictDeterministicReveal() {
        StakeRecord seed = new StakeRecord(validator.getPubKey(), BigInteger.TEN,
                validator.getPubKeyHash());
        byte[] expected = RandaoService.bootstrapProposerReveal(validator.getPubKey(), 42L);
        assertNotNull(expected);
        assertEquals(32, expected.length);

        SlotData good = new SlotData(42L, 0L, 0L, Sha256Hash.ZERO_HASH);
        good.setProposerReveal(expected);
        assertTrue(RandaoService.verifyProposerReveal(seed, good, null));

        SlotData missing = new SlotData(42L, 0L, 0L, Sha256Hash.ZERO_HASH);
        assertFalse(RandaoService.verifyProposerReveal(seed, missing, null),
                "a bootstrap seed may not omit its mandatory deterministic reveal");

        SlotData arbitrary = new SlotData(42L, 0L, 0L, Sha256Hash.ZERO_HASH);
        arbitrary.setProposerReveal(Sha256Hash.of("arbitrary".getBytes(StandardCharsets.UTF_8)).getBytes());
        assertFalse(RandaoService.verifyProposerReveal(seed, arbitrary, null),
                "an uncommitted seed cannot inject an arbitrary unbound reveal");

        assertArrayEquals(expected, RandaoService.proposerRevealForProposal(seed, validator, 42L, null));
    }

    @Test
    void everyBeaconInTheFixedChainWindowContributesItsReveal() throws Exception {
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        Map<Long, Block> byLength = new HashMap<>();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        blocks.put(genesis.getHash(), genesis);
        byLength.put(0L, genesis);
        Block prev = genesis;
        byte[] revealA = RandaoService.bootstrapProposerReveal(validator.getPubKey(), 1L);
        byte[] revealB = RandaoService.bootstrapProposerReveal(validator.getPubKey(), 2L);
        for (long cl = 1; cl <= 3 * S - 1; cl++) {
            Block b = beacon(prev, cl, cl % 2 == 0 ? revealB : revealA);
            blocks.put(b.getHash(), b);
            byLength.put(cl, b);
            prev = b;
        }
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(any(Sha256Hash.class))).thenAnswer(inv -> blocks.get(inv.getArgument(0)));
        when(store.getRewardChainLength(any(Sha256Hash.class))).thenReturn(-1L);

        List<RandaoService.ProposerRevealEntry> entries = RandaoService.collectProposerRevealEntries(
                prev, 2L, S, store);
        List<Long> covered = new ArrayList<>();
        for (RandaoService.ProposerRevealEntry entry : entries) {
            covered.add(entry.chainlength());
            assertTrue(entry.reveal().length == 32,
                    "every beacon in the boundary window has a reveal contribution");
        }
        List<Long> expected = new ArrayList<>();
        for (long cl = 2 * S; cl < 3 * S; cl++) {
            expected.add(cl);
        }
        assertEquals(expected, covered,
                "the window is every beacon at chainlength [B*S, (B+1)*S), ordered by position");
    }

    private Block beacon(Block prev, long chainlength, byte[] reveal) throws Exception {
        Block b = Block.createBlock(params, prev, prev);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(prev.getHash());
        ri.setBlocks(new HashSet<>());
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(chainlength, chainlength / S, 0L, prev.getHash());
        sd.setProposerReveal(reveal);
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        return b;
    }
}
