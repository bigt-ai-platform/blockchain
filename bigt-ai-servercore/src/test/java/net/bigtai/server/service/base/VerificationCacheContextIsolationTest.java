package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.AttestationSigner;
import net.bigtai.server.service.CasperService;
import net.bigtai.store.BlockStoreInterface;

/**
 * F-5 regression: the static verifier caches were keyed only by block hash.
 * Two in-JVM contexts evaluating the SAME block bytes under different
 * consensus parameters (here slotsPerEpoch 8 vs 16) must not share a cached
 * verdict.
 */
class VerificationCacheContextIsolationTest {

    @BeforeEach
    void clear() {
        ServiceBaseCheck.clearVerificationCaches();
    }

    @AfterEach
    void clearAfter() {
        ServiceBaseCheck.clearVerificationCaches();
    }

    @Test
    void twoContextsWithIdenticalBlockBytesButDifferentParametersDoNotShareAVerdict()
            throws Exception {
        TestParams paramsA = new TestParams();
        paramsA.setSlotsPerEpoch(8L);
        TestParams paramsB = new TestParams();
        paramsB.setSlotsPerEpoch(16L);

        PQKey voter = PQKey.createNewMLDSA();
        long targetEpoch = 10L;
        long slot = AttestationData.assignedSlot(voter.getPubKey(), targetEpoch,
                paramsA.getSlotsPerEpoch());
        AttestationData vote = new AttestationData();
        vote.setSlot(slot);
        vote.setEpoch(targetEpoch);
        vote.setSourceEpoch(targetEpoch - 1);
        vote.setTargetEpoch(targetEpoch);
        vote.setSourceCheckpoint(Sha256Hash.of("source".getBytes()));
        vote.setTargetCheckpoint(Sha256Hash.of("target".getBytes()));
        vote.setBeaconBlockHash(Sha256Hash.of("beacon".getBytes()));
        vote.setValidatorPubkey(voter.getPubKey());
        AttestationSigner.sign(vote, voter, paramsA);

        Sha256Hash prev = Sha256Hash.of("f5-parent".getBytes());
        Block block = Block.setBlock7(paramsA, prev, prev, BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction reward = new Transaction(paramsA);
        reward.setDataClassName("RewardInfo");
        reward.setData(new RewardInfo(prev, new HashSet<>(), 100L).toByteArray());
        block.addTransaction(reward);

        SlotData sd = new SlotData(slot + 1, targetEpoch + 1, 0L, prev);
        sd.setAttestations(new ArrayList<>(List.of(vote)));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));

        // Seed the OLD block-hash-only cache key the way a pre-fix context
        // would have. The fixed code must not consult it for a different
        // parameter digest.
        seedCachedPositive(block.validationArtifactKey());

        ServiceBaseCheck contextA = new ServiceBaseCheck(mock(ServerConfiguration.class), paramsA,
                null, null);
        ServiceBaseCheck contextB = new ServiceBaseCheck(mock(ServerConfiguration.class), paramsB,
                null, null);
        BlockStoreInterface store = mock(BlockStoreInterface.class);

        Method verify = ServiceBaseCheck.class.getDeclaredMethod("verifyEmbeddedAttestations",
                Block.class, SlotData.class, BlockStoreInterface.class);
        verify.setAccessible(true);

        // F-5: the cache key itself must include the parameter-set identity.
        // NetworkParameters.equals is id-only, so a digest cache keyed by
        // equality would still collide for these two TestParams instances.
        Method cacheKey = ServiceBaseCheck.class.getDeclaredMethod("verificationCacheKey",
                Block.class, BlockStoreInterface.class);
        cacheKey.setAccessible(true);
        Sha256Hash keyA = (Sha256Hash) cacheKey.invoke(contextA, block, store);
        Sha256Hash keyB = (Sha256Hash) cacheKey.invoke(contextB, block, store);
        assertNotEquals(keyA, keyB,
                "different parameter instances with the same id must produce distinct cache keys");

        assertTrue((Boolean) verify.invoke(contextA, block, sd, store),
                "precondition: under slotsPerEpoch 8 the vote is authentic and in-window");
        assertFalse((Boolean) verify.invoke(contextB, block, sd, store),
                "under slotsPerEpoch 16 the SAME block bytes are invalid (epoch/slot mismatch); "
                        + "context A's verdict must not be reused");
    }

    @SuppressWarnings("unchecked")
    private static void seedCachedPositive(Sha256Hash key) throws Exception {
        Field field = ServiceBaseCheck.class.getDeclaredField("EMBEDDED_ATT_CACHE");
        field.setAccessible(true);
        Map<Sha256Hash, Boolean> cache = (Map<Sha256Hash, Boolean>) field.get(null);
        cache.put(key, Boolean.TRUE);
    }
}
