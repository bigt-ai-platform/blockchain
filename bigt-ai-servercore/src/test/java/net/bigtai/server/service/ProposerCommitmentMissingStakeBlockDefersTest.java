package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.StakeRecord;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * F5 regression: a stake record whose STAKE block is present by hash but
 * unreadable/missing must DEFER, never be silently treated as an uncommitted
 * genesis seed that may use the deterministic bootstrap reveal. A malformed
 * (wrong-length) commitment also fails closed instead of becoming "absent".
 */
class ProposerCommitmentMissingStakeBlockDefersTest {

    private PQKey validator;

    @BeforeEach
    void setUp() {
        validator = PQKey.createNew();
    }

    @Test
    void missingStakeBlockDefersInsteadOfAllowingTheBootstrapReveal() throws Exception {
        StakeRecord record = new StakeRecord(validator.getPubKey(), BigInteger.TEN,
                validator.getPubKeyHash());
        record.setBlockHash(Sha256Hash.of("missing-stake-block".getBytes()));
        BlockStoreInterface store = emptyStore();

        SlotData bootstrap = new SlotData(9L, 0L, 0L, Sha256Hash.ZERO_HASH);
        bootstrap.setProposerReveal(RandaoService.bootstrapProposerReveal(validator.getPubKey(), 9L));
        assertThrows(TransientCheckException.class,
                () -> RandaoService.verifyProposerReveal(record, bootstrap, store),
                "missing STAKE ancestry must defer, not accept the bootstrap reveal");
        assertThrows(TransientCheckException.class,
                () -> RandaoService.proposerRevealForProposal(record, validator, 9L, store),
                "the proposer path must also defer on missing STAKE ancestry");
    }

    @Test
    void unreadableStakeBlockDefers() {
        StakeRecord record = new StakeRecord(validator.getPubKey(), BigInteger.TEN,
                validator.getPubKeyHash());
        record.setBlockHash(Sha256Hash.of("unreadable-stake-block".getBytes()));
        BlockStoreInterface store = unreadableStore();
        assertThrows(TransientCheckException.class,
                () -> RandaoService.proposerCommitmentFor(record, store));
        assertThrows(TransientCheckException.class,
                () -> RandaoService.verifyProposerReveal(record,
                        new SlotData(9L, 0L, 0L, Sha256Hash.ZERO_HASH), store));
    }

    @Test
    void wrongLengthCommitmentIsNeverTreatedAsUncommitted() {
        StakeRecord record = new StakeRecord(validator.getPubKey(), BigInteger.TEN,
                validator.getPubKeyHash());
        record.setRandaoCommitment(new byte[] { 1, 2, 3 });
        BlockStoreInterface store = emptyStore();

        SlotData bootstrap = new SlotData(9L, 0L, 0L, Sha256Hash.ZERO_HASH);
        bootstrap.setProposerReveal(RandaoService.bootstrapProposerReveal(validator.getPubKey(), 9L));
        assertThrows(TransientCheckException.class,
                () -> RandaoService.verifyProposerReveal(record, bootstrap, store),
                "a malformed commitment must not be downgraded to uncommitted");
        assertThrows(TransientCheckException.class,
                () -> RandaoService.proposerRevealForProposal(record, validator, 9L, store));
    }

    @Test
    void genuinelyUncommittedGenesisSeedStillUsesTheBootstrapReveal() throws Exception {
        StakeRecord seed = new StakeRecord(validator.getPubKey(), BigInteger.TEN,
                validator.getPubKeyHash());
        assertNull(RandaoService.proposerCommitmentFor(seed, emptyStore()));
        byte[] expected = RandaoService.bootstrapProposerReveal(validator.getPubKey(), 42L);
        assertNotNull(expected);
        assertArrayEquals(expected,
                RandaoService.proposerRevealForProposal(seed, validator, 42L, emptyStore()));
        SlotData good = new SlotData(42L, 0L, 0L, Sha256Hash.ZERO_HASH);
        good.setProposerReveal(expected);
        assertTrue(RandaoService.verifyProposerReveal(seed, good, emptyStore()));
    }

    private static BlockStoreInterface emptyStore() {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                ProposerCommitmentMissingStakeBlockDefersTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    if ("get".equals(method.getName())) {
                        return null;
                    }
                    return defaultValue(method.getReturnType());
                });
    }

    private static BlockStoreInterface unreadableStore() {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                ProposerCommitmentMissingStakeBlockDefersTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    if ("get".equals(method.getName())) {
                        throw new net.bigtai.exception.BlockStoreException("injected store read failure");
                    }
                    return defaultValue(method.getReturnType());
                });
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) {
            return false;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == Map.class) {
            return Map.of();
        }
        return null;
    }
}
