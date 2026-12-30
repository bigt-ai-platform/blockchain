package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.StateCodec.MalformedEncodingException;
import net.bigtai.state.StateTree;
import net.bigtai.state.ValidatorModule;
import net.bigtai.store.BlockStoreInterface;

/** A.5/R16 validator module leaves and active-set validation. */
class ValidatorModuleBuilderTest {

    private static byte[] pubkey(int tag) {
        byte[] key = new byte[ValidatorModule.PUBKEY_BYTES];
        key[0] = (byte) ((tag >>> 8) & 0xFF);
        key[1] = (byte) (tag & 0xFF);
        Arrays.fill(key, 2, key.length, (byte) 0x5A);
        return key;
    }

    private static StakeRecord record(int tag, long amount) {
        return new StakeRecord(pubkey(tag), BigInteger.valueOf(amount), new byte[32]);
    }

    private static NetworkParameters params(long slots) {
        NetworkParameters params = new TestParams();
        params.setSlotsPerEpoch(slots);
        return params;
    }

    @Test
    void sortsByRawPubkeyAndBuildsExactLeaves() {
        byte[] k1 = pubkey(1);
        byte[] k2 = pubkey(2);
        byte[] k3 = pubkey(3);
        // Insert deliberately unsorted.
        List<StakeRecord> records = List.of(
                new StakeRecord(k3, BigInteger.valueOf(1_000_000L), new byte[32]),
                new StakeRecord(k1, BigInteger.valueOf(2_000_000L), new byte[32]),
                new StakeRecord(k2, BigInteger.valueOf(3_000_000L), new byte[32]));

        ValidatorModuleBuilder.Result result = ValidatorModuleBuilder.fromStakeRecords(records);

        assertEquals(3, result.entries().size());
        assertArrayEquals(k1, result.entries().get(0).pubkey());
        assertArrayEquals(k2, result.entries().get(1).pubkey());
        assertArrayEquals(k3, result.entries().get(2).pubkey());
        assertEquals(0L, result.indexedEntries().get(0).activationIndex());
        assertEquals(1L, result.indexedEntries().get(1).activationIndex());
        assertEquals(2L, result.indexedEntries().get(2).activationIndex());

        for (int i = 0; i < result.entries().size(); i++) {
            ValidatorModule.Entry entry = result.entries().get(i);
            StateTree.Leaf leaf = result.validatorLeaves().get(i);
            // The leaf key material uses the exact R19/A.5 domain tag.
            assertArrayEquals(StateTree.keyMaterial("validator-module", entry.pubkey()),
                    leaf.keyMaterial());
            assertArrayEquals(StateTree.keyMaterial("validator-module", entry.pubkey()),
                    ValidatorModule.keyMaterial(entry.pubkey()));
            assertArrayEquals(ValidatorModule.encodeValue(entry.weight(), i),
                    leaf.valueBytes());
        }
        assertArrayEquals(StateTree.root("validator", result.validatorLeaves()),
                result.validatorRoot());
        assertArrayEquals(ValidatorModule.root(result.entries()), result.validatorRoot());
    }

    @Test
    void activationIndexGoldenValueForWeight1000Index7() {
        byte[] expected = new byte[] {
                0x00, 0x00, 0x00, 0x02, 0x03, (byte) 0xE8,
                0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x07
        };
        assertArrayEquals(expected, ValidatorModule.encodeValue(
                BigInteger.valueOf(1000L), 7L));

        List<ValidatorModule.Entry> entries = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            entries.add(new ValidatorModule.Entry(pubkey(i + 1), BigInteger.valueOf(1000L)));
        }
        ValidatorModuleBuilder.Result result = ValidatorModuleBuilder.fromEntries(entries);
        assertEquals(7L, result.indexedEntries().get(7).activationIndex());
        assertArrayEquals(expected, result.validatorLeaves().get(7).valueBytes());
    }

    @Test
    void rejectsDuplicateEmptyOversizedAndNonPositiveSets() {
        byte[] k1 = pubkey(1);
        byte[] k2 = pubkey(2);

        // Empty set.
        assertThrows(MalformedEncodingException.class,
                () -> ValidatorModuleBuilder.fromEntries(List.of()));
        assertThrows(MalformedEncodingException.class,
                () -> ValidatorModuleBuilder.fromStakeRecords(List.of()));

        // Duplicate pubkey.
        assertThrows(MalformedEncodingException.class,
                () -> ValidatorModuleBuilder.fromEntries(List.of(
                        new ValidatorModule.Entry(k1, BigInteger.TEN),
                        new ValidatorModule.Entry(k1, BigInteger.TEN))));

        // Empty and malformed pubkeys.
        assertThrows(MalformedEncodingException.class,
                () -> ValidatorModuleBuilder.fromEntries(List.of(
                        new ValidatorModule.Entry(new byte[0], BigInteger.TEN))));
        assertThrows(MalformedEncodingException.class,
                () -> ValidatorModuleBuilder.fromEntries(List.of(
                        new ValidatorModule.Entry(new byte[12], BigInteger.TEN))));
        assertThrows(MalformedEncodingException.class,
                () -> ValidatorModuleBuilder.fromStakeRecords(List.of(
                        new StakeRecord(new byte[0], BigInteger.TEN, new byte[32]))));

        // Non-positive weight.
        assertThrows(MalformedEncodingException.class,
                () -> ValidatorModuleBuilder.fromEntries(List.of(
                        new ValidatorModule.Entry(k1, BigInteger.ZERO))));
        assertThrows(MalformedEncodingException.class,
                () -> ValidatorModuleBuilder.fromEntries(List.of(
                        new ValidatorModule.Entry(k1, BigInteger.valueOf(-1)))));
        assertThrows(MalformedEncodingException.class,
                () -> ValidatorModuleBuilder.fromStakeRecords(List.of(
                        new StakeRecord(k2, BigInteger.ZERO, new byte[32]))));

        // Oversized set (> MAX_ACTIVE_VALIDATORS).
        List<ValidatorModule.Entry> tooMany = new ArrayList<>();
        for (int i = 0; i < ValidatorModule.MAX_ACTIVE_VALIDATORS + 1; i++) {
            tooMany.add(new ValidatorModule.Entry(pubkey(i + 1), BigInteger.TEN));
        }
        assertThrows(MalformedEncodingException.class,
                () -> ValidatorModuleBuilder.fromEntries(tooMany));
    }

    @Test
    void activeSetIsReadOnAncestryAtCheckpoint() {
        NetworkParameters params = params(8);
        Sha256Hash checkpoint = Sha256Hash.of("checkpoint-C".getBytes());
        List<StakeRecord> active = List.of(record(2, 2_000_000L), record(1, 1_000_000L));
        FakeActiveStore store = new FakeActiveStore(params, active);

        ValidatorModuleBuilder.Result result = ValidatorModuleBuilder.build(store.proxy(),
                params, checkpoint, 16L);

        assertEquals(1, store.ancestryReads.size());
        assertEquals(2L, store.ancestryReads.get(0).epoch); // 16 / 8
        assertEquals(checkpoint, store.ancestryReads.get(0).anchor);
        assertEquals(2, result.entries().size());
        assertArrayEquals(pubkey(1), result.entries().get(0).pubkey());
        assertArrayEquals(pubkey(2), result.entries().get(1).pubkey());
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.contains("chainEpoch=2")));
        assertArrayEquals(StateTree.root("validator", result.validatorLeaves()),
                result.validatorRoot());
    }

    @Test
    void buildDefersWhenActiveStakeStateIsUnavailable() {
        NetworkParameters params = params(8);
        Sha256Hash checkpoint = Sha256Hash.of("checkpoint-unavailable".getBytes());
        FakeActiveStore store = new FakeActiveStore(params, List.of());
        store.failOnActiveRead = true;

        assertThrows(TransientCheckException.class, () -> ValidatorModuleBuilder.build(
                store.proxy(), params, checkpoint, 16L));
    }

    // ------------------------------------------------------------------
    // Finding 2: the validator module must seat the canonical logical
    // checkpoint epoch, not the chainlength-derived epoch.
    // ------------------------------------------------------------------

    @Test
    void missedSlotLogicalEpochSeatsValidatorsForTheLogicalEpoch() throws Exception {
        NetworkParameters params = params(8);
        Sha256Hash checkpoint = Sha256Hash.of("checkpoint-missed-slot".getBytes());
        // chainlength 23 derives epoch 2, but a missed-slot boundary makes the
        // canonical logical checkpoint epoch 3. The two epochs have different
        // seated sets.
        FakeActiveStore store = new FakeActiveStore(params, List.of());
        store.activeByEpoch = Map.of(
                2L, List.of(record(1, 1_000_000L)),
                3L, List.of(record(1, 1_000_000L), record(2, 2_000_000L)));
        // A reward-ancestry witness at chainlength 25 whose parent is the
        // checkpoint at chainlength 23 proves the missed epoch-3 boundary at
        // chainlength 24.
        Map<Sha256Hash, Long> chainlengthByHash = new HashMap<>();
        store.putFact(checkpoint, 23L, null, chainlengthByHash);
        Sha256Hash witnessHash = Sha256Hash.of("validator-witness-25".getBytes());
        store.putFact(witnessHash, 25L, checkpoint, chainlengthByHash);
        net.bigtai.state.SnapshotSelector.Witness witness =
                new net.bigtai.state.SnapshotSelector.Witness(witnessHash.getBytes(), 25L);

        ValidatorModuleBuilder.Result logical = ValidatorModuleBuilder.build(store.proxy(),
                params, checkpoint, 23L, 3L, witness);
        ValidatorModuleBuilder.Result derived = ValidatorModuleBuilder.build(store.proxy(),
                params, checkpoint, 23L);

        assertEquals(3L, store.ancestryReads.get(0).epoch,
                "the logical epoch must drive the seated active set");
        assertEquals(2L, store.ancestryReads.get(1).epoch,
                "the historical overload still derives chainlength / slotsPerEpoch");
        assertEquals(2, logical.entries().size());
        assertEquals(1, derived.entries().size());
        assertTrue(logical.diagnostics().stream().anyMatch(d -> d.contains("chainEpoch=3")),
                logical.diagnostics().toString());
        assertFalse(Arrays.equals(logical.validatorRoot(), derived.validatorRoot()),
                "the missed-slot snapshot validator entries must differ from the derived set");

        List<StakeRecord> seated = SlotService.seatValidatorsForEpoch(3L, checkpoint,
                store.proxy(), 8L);
        assertArrayEquals(ValidatorModuleBuilder.fromStakeRecords(seated).validatorRoot(),
                logical.validatorRoot(),
                "validator entries must equal seatValidatorsForEpoch(logicalEpoch, ...)");

        // A missed-slot claim without a witness is refused.
        assertThrows(TransientCheckException.class, () -> ValidatorModuleBuilder.build(
                store.proxy(), params, checkpoint, 23L, 3L, null));
        // A forged self-witness claiming a chainlength above the boundary is refused.
        assertThrows(TransientCheckException.class, () -> ValidatorModuleBuilder.build(
                store.proxy(), params, checkpoint, 23L, 3L,
                new net.bigtai.state.SnapshotSelector.Witness(checkpoint.getBytes(), 25L)));
        // A witness above the boundary whose canonical walk lands on a different
        // block is refused.
        Sha256Hash other = Sha256Hash.of("other-boundary-23".getBytes());
        Map<Sha256Hash, Long> otherChain = new HashMap<>();
        store.putFact(other, 23L, null, otherChain);
        Sha256Hash wrongWitness = Sha256Hash.of("wrong-witness-25".getBytes());
        store.putFact(wrongWitness, 25L, other, otherChain);
        assertThrows(TransientCheckException.class, () -> ValidatorModuleBuilder.build(
                store.proxy(), params, checkpoint, 23L, 3L,
                new net.bigtai.state.SnapshotSelector.Witness(wrongWitness.getBytes(), 25L)));

        // A logical epoch beyond derived + 1 is refused.
        assertThrows(MalformedEncodingException.class, () -> ValidatorModuleBuilder.build(
                store.proxy(), params, checkpoint, 23L, 4L));
        // An exact chainlength boundary claiming derived + 1 is refused.
        assertThrows(MalformedEncodingException.class, () -> ValidatorModuleBuilder.build(
                store.proxy(), params, checkpoint, 16L, 3L));
        // A lower logical epoch is refused.
        assertThrows(MalformedEncodingException.class, () -> ValidatorModuleBuilder.build(
                store.proxy(), params, checkpoint, 23L, 1L));
    }

    private record ActiveRead(long epoch, Sha256Hash anchor) {
    }

    private static final class FakeActiveStore implements java.lang.reflect.InvocationHandler {
        final NetworkParameters params;
        final List<StakeRecord> active;
        final List<ActiveRead> ancestryReads = new ArrayList<>();
        boolean failOnActiveRead;
        Map<Long, List<StakeRecord>> activeByEpoch = Map.of();
        final Map<String, byte[]> pos = new HashMap<>();
        final Map<Sha256Hash, Long> chainlengthByHash = new HashMap<>();

        List<StakeRecord> activeAt(long epoch) {
            List<StakeRecord> byEpoch = activeByEpoch.get(epoch);
            return byEpoch != null ? byEpoch : active;
        }

        FakeActiveStore(NetworkParameters params, List<StakeRecord> active) {
            this.params = params;
            this.active = active;
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        void putFact(Sha256Hash hash, long chainlength, Sha256Hash prev,
                Map<Sha256Hash, Long> chain) {
            chain.put(hash, chainlength);
            chainlengthByHash.put(hash, chainlength);
            String body = "C|1\nR|" + chainlength + "|0|"
                    + (prev == null ? "-" : prev.toString()) + "\n";
            pos.put("brfact/" + BranchFacts.key(hash),
                    body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args)
                throws Throwable {
            switch (method.getName()) {
                case "getParams":
                    return params;
                case "getActiveStakeDepositsOnAncestry":
                    if (failOnActiveRead) {
                        throw new BlockStoreException("stake table unavailable");
                    }
                    ancestryReads.add(new ActiveRead((Long) args[0], (Sha256Hash) args[1]));
                    return new ArrayList<>(activeAt((Long) args[0]));
                case "getActiveStakeDepositsOnAncestryAtPosition":
                    if (failOnActiveRead) {
                        throw new BlockStoreException("stake table unavailable");
                    }
                    ancestryReads.add(new ActiveRead((Long) args[0], (Sha256Hash) args[1]));
                    return new ArrayList<>(activeAt((Long) args[0]));
                case "isBlockPruned":
                    return false;
                case "getBlockSlot":
                    return -1L;
                case "get":
                case "getBlockWrap":
                case "getBlockType":
                    return null;
                case "getPosState":
                    return pos.get(args[0] + "/" + args[1]);
                case "getRewardChainLength":
                    return chainlengthByHash.getOrDefault(args[0], -1L);
                case "getPosStateKeysByServicePrefix":
                    return new java.util.HashSet<>();
                case "getPosStateByServicePrefix":
                    return new HashMap<>();
                case "toString":
                    return "validator-active-fake";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    }
                    if (method.getReturnType() == long.class) {
                        return -1L;
                    }
                    if (method.getReturnType() == int.class) {
                        return 0;
                    }
                    if (method.getReturnType() == List.class) {
                        return new ArrayList<>();
                    }
                    if (method.getReturnType() == Map.class) {
                        return new HashMap<>();
                    }
                    return null;
            }
        }
    }
}
