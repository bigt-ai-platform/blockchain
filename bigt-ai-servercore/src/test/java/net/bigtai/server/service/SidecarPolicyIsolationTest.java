package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.BridgeValidatorSetCommitment;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-26 review finding 4: whether a bridge sidecar counts for finality is
 * decided by the chain's own parameters, never a process-wide static. Two
 * contexts/chains sharing a JVM must not overwrite each other, and an absent
 * policy must fail closed instead of treating sidecar-less votes as countable.
 */
class SidecarPolicyIsolationTest {

    private static final long TARGET_EPOCH = 1L;

    @AfterEach
    void clearPolicy() {
        CasperService.useAttestationPolicy(null);
    }

    @Test
    void twoContextsWithDifferentChainParametersDoNotSharePolicy() throws Exception {
        Fixture light = new Fixture(true);
        Fixture plain = new Fixture(false);

        CasperService lightCasper = new CasperService();
        set(lightCasper, "networkParameters", light.params);
        CasperService plainCasper = new CasperService();
        set(plainCasper, "networkParameters", plain.params);

        // Poison the static legacy policy in both directions between calls.
        CasperService.useAttestationPolicy(plain.params);
        assertFalse(lightCasper.bridgeSidecarCountsForFinalityOnChain(
                        light.sidecarless, light.store.proxy()),
                "a light-client chain must require the sidecar even when another chain set the static");
        CasperService.useAttestationPolicy(light.params);
        assertTrue(plainCasper.bridgeSidecarCountsForFinalityOnChain(
                        plain.sidecarless, plain.store.proxy()),
                "a non-light-client chain keeps sidecars optional even when another chain set the static");

        // Interleave the two instances repeatedly.
        assertTrue(lightCasper.bridgeSidecarCountsForFinalityOnChain(
                        light.valid, light.store.proxy()),
                "the valid sidecar counts on the light-client chain");
        assertTrue(plainCasper.bridgeSidecarCountsForFinalityOnChain(
                        plain.valid, plain.store.proxy()),
                "the sidecar remains optional on the non-light-client chain");
        assertFalse(lightCasper.bridgeSidecarCountsForFinalityOnChain(
                        light.sidecarless, light.store.proxy()));
        assertTrue(plainCasper.bridgeSidecarCountsForFinalityOnChain(
                        plain.sidecarless, plain.store.proxy()));
    }

    @Test
    void absentPolicyFailsClosedInsteadOfCountingSidecarlessVotes() throws Exception {
        Fixture light = new Fixture(true);

        // Explicit null resolves the store's light-client parameters: a
        // sidecar-less vote is excluded.
        assertFalse(CasperService.bridgeSidecarCountsForFinality(
                        light.sidecarless, light.store.proxy(), null),
                "an absent explicit policy resolved from a light-client store must fail closed");

        // No policy anywhere: the chain requirement cannot be established, so
        // the vote must not be counted (the old static-unset path returned true).
        BlockStoreInterface noParams = (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if ("getParams".equals(method.getName())) {
                        return null;
                    }
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class) {
                        return false;
                    }
                    if (rt == long.class) {
                        return -1L;
                    }
                    if (rt == int.class) {
                        return 0;
                    }
                    return null;
                });
        assertFalse(CasperService.bridgeSidecarCountsForFinality(
                        light.valid, noParams, null),
                "no chain policy must fail closed even for a vote that carries a sidecar");
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static final class Fixture {
        final TestParams params = new TestParams();
        final BranchTestStore store;
        final AttestationData sidecarless;
        final AttestationData valid;

        Fixture(boolean lightClient) throws Exception {
            params.setBridgeLightClientEnabled(lightClient);
            long slots = params.getSlotsPerEpoch();
            store = new BranchTestStore(params);
            long boundaryChainlength = TARGET_EPOCH * slots;
            PQKey voter = PQKey.createNewMLDSA();

            StakeRecord deposit = new StakeRecord(voter.getPubKey(),
                    StakeService.MIN_STAKE, voter.getPubKeyHash());
            deposit.setActivatedEpoch(0L);
            store.saveStakeDeposit(deposit);
            List<StakeRecord> active = new ArrayList<>(store.deposits.values());
            Sha256Hash setHash = BridgeValidatorSetCommitment.hashStakeRecords(active);

            Sha256Hash prevReward = Sha256Hash.ZERO_HASH;
            Block target = Block.setBlock7(params, Sha256Hash.ZERO_HASH,
                    Sha256Hash.ZERO_HASH, BlockType.BLOCKTYPE_BEACON.name(),
                    boundaryChainlength, 0);
            Transaction reward = new Transaction(params);
            reward.setDataClassName("RewardInfo");
            RewardInfo info = new RewardInfo(prevReward, new HashSet<>(), boundaryChainlength);
            info.setValidatorSetHash(setHash);
            reward.setData(info.toByteArray());
            target.addTransaction(reward);
            target.invalidateTransactionHashes();
            store.putBlock(target, boundaryChainlength, true);
            BridgeLightClientCommitments.recordConfirmedReferences(target, List.of(),
                    params, store.proxy());
            Sha256Hash root = BridgeLightClientCommitments.confirmedRootForBoundary(
                    store.proxy(), target.getHash(), boundaryChainlength);

            Sha256Hash source = Sha256Hash.of("sidecar-policy-source".getBytes());
            sidecarless = vote(voter, source, target.getHash());
            valid = vote(voter, source, target.getHash());
            Sha256Hash digest = BridgeCheckpointDigest.signingDigest(params.getChainId(),
                    TARGET_EPOCH - 1, source, TARGET_EPOCH, target.getHash(), setHash, root);
            valid.setBridgeCheckpointSignature(voter.sign(digest).serialize());
        }

        private AttestationData vote(PQKey voter, Sha256Hash source, Sha256Hash target) {
            AttestationData att = new AttestationData();
            att.setSlot(TARGET_EPOCH * params.getSlotsPerEpoch());
            att.setEpoch(TARGET_EPOCH);
            att.setSourceEpoch(TARGET_EPOCH - 1);
            att.setTargetEpoch(TARGET_EPOCH);
            att.setSourceCheckpoint(source);
            att.setTargetCheckpoint(target);
            att.setBeaconBlockHash(target);
            att.setValidatorPubkey(voter.getPubKey());
            return att;
        }
    }
}
