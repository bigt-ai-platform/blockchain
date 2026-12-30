package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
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
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * F1 regression: the frozen validator snapshot must preserve the proposer
 * identity facts (RANDAO commitment and the originating STAKE block hash).
 * Encoding only pubkey:amount turned every committed validator read from a
 * snapshot into an "uncommitted" seed, so the deterministic bootstrap reveal
 * was accepted while a node deriving the same boundary from chain state
 * required the committed preimage — a consensus split.
 */
class ValidatorSnapshotRevealCommitmentTest {

    private NetworkParameters params;
    private long spe;
    private PQKey validator;
    private byte[] commitment;
    private Sha256Hash stakeBlockHash;
    private Block genesis;
    private Block boundary;

    @BeforeEach
    void setUp() throws Exception {
        params = TestParams.get();
        spe = params.getSlotsPerEpoch();
        validator = PQKey.createNew();
        commitment = RandaoService.proposerCommitment(validator);
        assertNotNull(commitment);
        assertNotNull(validator.getPubKey());
        stakeBlockHash = Sha256Hash.of("stake-block-origin".getBytes(StandardCharsets.UTF_8));
        genesis = UtilGeneseBlock.createGenesis(params);
        boundary = beacon(genesis, 2L * spe, 2L * spe, 11);
    }

    @Test
    void snapshotRoundTripPreservesCommitmentAndBothSidesRequireTheCommittedReveal() throws Exception {
        StakeRecord active = activeValidator();
        FixtureStore withSnapshot = new FixtureStore(active);
        withSnapshot.put(genesis);
        withSnapshot.put(boundary);
        FixtureStore derived = new FixtureStore(active);
        derived.put(genesis);
        derived.put(boundary);

        long snapshotEpoch = 2L;
        SlotService.snapshotValidatorsForEpoch(snapshotEpoch, boundary.getHash(),
                withSnapshot.proxy(), spe, 2L);
        assertNotNull(withSnapshot.pos.get("posvalidators/"
                + SlotService.boundarySnapshotKey(snapshotEpoch, boundary.getHash())));

        List<StakeRecord> fromSnapshot = SlotService.getValidatorSnapshot(snapshotEpoch,
                boundary.getHash(), withSnapshot.proxy(), spe);
        List<StakeRecord> fromDerived = SlotService.getValidatorSnapshot(snapshotEpoch,
                boundary.getHash(), derived.proxy(), spe);
        assertEquals(1, fromSnapshot.size());
        assertEquals(1, fromDerived.size());
        StakeRecord snap = fromSnapshot.get(0);
        StakeRecord der = fromDerived.get(0);
        assertEquals(Utils.HEX.encode(validator.getPubKey()), Utils.HEX.encode(snap.getPubkey()));
        assertEquals(Utils.HEX.encode(commitment), Utils.HEX.encode(snap.getRandaoCommitment()),
                "the snapshot must preserve the RANDAO commitment");
        assertEquals(stakeBlockHash, snap.getBlockHash(),
                "the snapshot must preserve the originating STAKE block hash");
        assertEquals(Utils.HEX.encode(der.getRandaoCommitment()),
                Utils.HEX.encode(snap.getRandaoCommitment()),
                "snapshot-present and chain-derived reads must agree");

        // Real beacon carrying the mandatory proposer reveal, decoded through
        // the production SlotData codec.
        byte[] committedReveal = RandaoService.proposerRevealForProposal(snap, validator,
                77L, withSnapshot.proxy());
        assertNotNull(committedReveal, "the captured snapshot must still produce the committed reveal");
        SlotData committed = decodeFromBeacon(77L, committedReveal);
        assertTrue(RandaoService.verifyProposerReveal(snap, committed, withSnapshot.proxy()),
                "snapshot-present node accepts the committed reveal");
        assertTrue(RandaoService.verifyProposerReveal(der, committed, derived.proxy()),
                "chain-derived node accepts the committed reveal");
        assertTrue(RandaoService.verifyProposerReveal(der, committed, withSnapshot.proxy()));

        SlotData bootstrap = decodeFromBeacon(77L,
                RandaoService.bootstrapProposerReveal(validator.getPubKey(), 77L));
        assertFalse(RandaoService.verifyProposerReveal(snap, bootstrap, withSnapshot.proxy()),
                "a committed validator's snapshot record may not accept the bootstrap reveal");
        assertFalse(RandaoService.verifyProposerReveal(der, bootstrap, derived.proxy()),
                "neither side may accept the bootstrap reveal for a committed validator");

        // The proposer path from the snapshot must not silently fall back to
        // the bootstrap value either.
        org.junit.jupiter.api.Assertions.assertArrayEquals(committedReveal,
                RandaoService.proposerRevealForProposal(snap, validator, 77L, withSnapshot.proxy()));
    }

    @Test
    void malformedSnapshotCommitmentIsNotDowngradedToUncommitted() {
        FixtureStore store = new FixtureStore(activeValidator());
        store.put(genesis);
        store.put(boundary);
        String malformed = Utils.HEX.encode(validator.getPubKey()) + ":10:"
                + Utils.HEX.encode(stakeBlockHash.getBytes()) + ":010203";
        store.pos.put("posvalidators/" + SlotService.boundarySnapshotKey(2L, boundary.getHash()),
                malformed.getBytes(StandardCharsets.UTF_8));
        assertThrows(TransientCheckException.class,
                () -> SlotService.getValidatorSnapshot(2L, boundary.getHash(), store.proxy(), spe),
                "a wrong-length snapshot commitment must fail closed, never decode as uncommitted");
    }

    /**
     * F1: a legacy two-field (pubkey:amount) row carries no STAKE block hash
     * and no commitment. Decoding it as an uncommitted record let this node
     * accept the deterministic bootstrap reveal for a committed validator while
     * a node deriving the same boundary from chain state required the committed
     * preimage. It must fail closed (defer), never decode as uncommitted.
     */
    @Test
    void legacyTwoFieldSnapshotRowFailsClosedInsteadOfDecodingAsUncommitted() {
        FixtureStore store = new FixtureStore(activeValidator());
        store.put(genesis);
        store.put(boundary);
        byte[] legacy = (Utils.HEX.encode(validator.getPubKey()) + ":10")
                .getBytes(StandardCharsets.UTF_8);

        store.pos.put("posvalidators/" + SlotService.boundarySnapshotKey(2L, boundary.getHash()), legacy);
        assertThrows(TransientCheckException.class,
                () -> SlotService.getValidatorSnapshot(2L, boundary.getHash(), store.proxy(), spe),
                "a legacy boundary snapshot row must fail closed, not decode as uncommitted");

        store.pos.remove("posvalidators/" + SlotService.boundarySnapshotKey(2L, boundary.getHash()));
        store.pos.put("posvalidators/validators_2", legacy);
        assertThrows(TransientCheckException.class,
                () -> SlotService.getValidatorSnapshot(2L, store.proxy()),
                "a legacy shared snapshot row must fail closed, not decode as uncommitted");
    }

    @Test
    void legacyFiveFieldBoundarySnapshotStillDecodes() {
        FixtureStore store = new FixtureStore(activeValidator());
        store.put(genesis);
        store.put(boundary);
        String legacy = Utils.HEX.encode(validator.getPubKey()) + ":10:"
                + Utils.HEX.encode(stakeBlockHash.getBytes()) + ":"
                + Utils.HEX.encode(commitment) + ":77";
        store.pos.put("posvalidators/" + SlotService.boundarySnapshotKey(2L, boundary.getHash()),
                legacy.getBytes(StandardCharsets.UTF_8));

        List<StakeRecord> read = SlotService.getValidatorSnapshot(2L, boundary.getHash(),
                store.proxy(), spe);
        assertEquals(1, read.size(), "legacy five-field row must remain readable");
        assertEquals(stakeBlockHash, read.get(0).getBlockHash());
        assertEquals(Utils.HEX.encode(commitment),
                Utils.HEX.encode(read.get(0).getRandaoCommitment()));
        assertEquals(77L, read.get(0).getLeaseEndEpoch());
        assertNull(read.get(0).getTxHash(),
                "legacy row has no stake identity and must decode with it absent");
        assertEquals(-1L, read.get(0).getActivatedEpoch());
    }

    private StakeRecord activeValidator() {
        StakeRecord record = new StakeRecord(validator.getPubKey(), net.bigtai.core.StakeWeights.MIN_STAKE,
                validator.getPubKeyHash());
        record.setActivatedEpoch(0);
        record.setBlockHash(stakeBlockHash);
        record.setRandaoCommitment(commitment);
        return record;
    }

    private SlotData decodeFromBeacon(long slot, byte[] reveal) throws Exception {
        Block candidate = Block.createBlock(params, boundary, boundary);
        candidate.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(3L * spe);
        ri.setPrevRewardHash(boundary.getHash());
        ri.setBlocks(new HashSet<>());
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        candidate.addTransaction(rtx);
        SlotData sd = new SlotData(slot, slot / spe, 0L, boundary.getHash());
        sd.setProposerReveal(reveal);
        candidate.addTransaction(SlotDataCodec.toTransaction(params, sd));
        SlotData decoded = SlotDataCodec.of(candidate);
        assertNotNull(decoded, "fixture beacon must carry decodable SlotData");
        return decoded;
    }

    private Block beacon(Block parent, long slot, long chainlength, int discriminator) throws Exception {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new HashSet<>());
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(slot, slot / spe, discriminator, parent.getHash());
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        return b;
    }

    private static final class FixtureStore implements InvocationHandler {
        final Map<String, byte[]> pos = new HashMap<>();
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final List<StakeRecord> active = new ArrayList<>();

        FixtureStore(StakeRecord record) {
            active.add(record);
        }

        void put(Block b) {
            blocks.put(b.getHash(), b);
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] arguments) {
            switch (method.getName()) {
                case "getActiveStakeDeposits":
                case "getActiveStakeDepositsOnAncestry":
                    return new ArrayList<>(active);
                case "getPosState":
                    return pos.get(arguments[0] + "/" + arguments[1]);
                case "savePosState":
                    pos.put(arguments[0] + "/" + arguments[1], (byte[]) arguments[2]);
                    return null;
                case "deletePosState":
                    pos.remove(arguments[0] + "/" + arguments[1]);
                    return null;
                case "get":
                    return blocks.get(arguments[0]);
                case "toString":
                    return "ValidatorSnapshotFixtureStore";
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
