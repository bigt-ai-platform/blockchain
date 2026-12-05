package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * H1 (2026-12-09 review): a store read failure is missing chain state, not an
 * empty result. These sites used to fold the failure into a value (empty stake,
 * empty snapshot, no boundary, no reward parent), which changed fork choice or
 * election. Each case asserts the deferral signal instead.
 */
class ReadFailureIsNotAVerdictTest {

    @Test
    void branchStakeDefersOnAReadFailure() throws Exception {
        NetworkParameters params = TestParams.get();
        GhostService ghost = new GhostService();
        set(ghost, "networkParameters", params);

        Block tip = Block.setBlock7(params, Sha256Hash.of("tip".getBytes()),
                Sha256Hash.of("tip".getBytes()), BlockType.BLOCKTYPE_BEACON.name(), 0, 0);

        BlockStoreInterface store = throwingStore("getActiveStakeDepositsOnAncestry", tip);
        assertThrows(TransientCheckException.class, () -> ghost.branchStake(store, tip.getHash()));
    }

    @Test
    void validatorSnapshotDefersOnAReadFailure() {
        NetworkParameters params = TestParams.get();
        Sha256Hash boundary = Sha256Hash.of("boundary".getBytes());
        BlockStoreInterface store = throwingStore("getPosState", null);
        assertThrows(TransientCheckException.class,
                () -> SlotService.getValidatorSnapshot(2L, boundary, store, params.getSlotsPerEpoch()));
    }

    @Test
    void epochBoundaryDefersOnAReadFailure() throws Exception {
        NetworkParameters params = TestParams.get();
        CasperService casper = new CasperService();
        set(casper, "networkParameters", params);
        BlockStoreInterface store = throwingStore("getMaxConfirmedReward", null);
        assertThrows(TransientCheckException.class, () -> casper.epochBoundaryHash(2L, store));
    }

    @Test
    void boundaryHashDefersOnAnAncestryReadFailure() throws Exception {
        NetworkParameters params = TestParams.get();
        long spe = params.getSlotsPerEpoch();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Sha256Hash prev = Sha256Hash.of("prev".getBytes());

        Block anchor = Block.createBlock(params, genesis, genesis);
        anchor.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction rtx = new Transaction(params);
        rtx.setData(new RewardInfo(prev, new java.util.HashSet<>(), 4 * spe).toByteArray());
        anchor.addTransaction(rtx);
        anchor.addTransaction(SlotDataCodec.toTransaction(params,
                new SlotData(4 * spe, 4, 0, genesis.getHash())));

        BlockStoreInterface store = throwingStore("get", anchor, prev);
        assertThrows(TransientCheckException.class,
                () -> RandaoService.boundaryHashForSnapshot(anchor, 4 * spe, spe, store));
    }

    /**
     * FIN-4 (review 2026-12-05): an unreadable ancestry is not "nothing
     * finalized"; it must abort the confirming batch.
     */
    @Test
    void ancestryFinalityDefersOnAStoreFailure() throws Exception {
        NetworkParameters params = TestParams.get();
        long spe = params.getSlotsPerEpoch();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Sha256Hash prev = Sha256Hash.of("fin-prev".getBytes());
        Block beacon = Block.createBlock(params, genesis, genesis);
        beacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction rtx = new Transaction(params);
        rtx.setData(new RewardInfo(prev, new java.util.HashSet<>(), 4 * spe).toByteArray());
        beacon.addTransaction(rtx);

        BlockStoreInterface store = (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if (method.getName().equals("get")) {
                        if (beacon.getHash().equals(args[0])) {
                            return beacon;
                        }
                        if (prev.equals(args[0])) {
                            throw new net.bigtai.exception.BlockStoreException("injected ancestry failure");
                        }
                        return null;
                    }
                    if (method.getName().equals("isBlockPruned")) {
                        return false;
                    }
                    if (method.getName().equals("getRewardConfirmed")) {
                        return true;
                    }
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    }
                    if (method.getReturnType() == long.class) {
                        return 0L;
                    }
                    if (method.getReturnType() == int.class) {
                        return 0;
                    }
                    if (method.getReturnType() == java.util.List.class) {
                        return new java.util.ArrayList<>();
                    }
                    if (method.getReturnType() == java.util.Set.class) {
                        return new java.util.HashSet<>();
                    }
                    if (method.getReturnType() == java.util.Map.class) {
                        return new java.util.HashMap<>();
                    }
                    if (method.getName().equals("toString")) {
                        return "ancestry-failure";
                    }
                    if (method.getName().equals("hashCode")) {
                        return System.identityHashCode(proxy);
                    }
                    if (method.getName().equals("equals")) {
                        return proxy == args[0];
                    }
                    return null;
                });
        assertThrows(TransientCheckException.class,
                () -> CasperService.finalizedEpochOnAncestry(beacon, store, spe, 4L, 10L));
    }

    /**
     * VAL-8 (review 2026-12-05): a store failure while placing the spending
     * block must defer, not become epoch 0 and then a guarded verdict.
     */
    @Test
    void stakeChainPositionDefersOnAStoreFailure() throws Exception {
        NetworkParameters params = TestParams.get();
        long spe = params.getSlotsPerEpoch();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Sha256Hash prev = Sha256Hash.of("pos-prev".getBytes());
        Block beacon = Block.createBlock(params, genesis, genesis);
        beacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction rtx = new Transaction(params);
        rtx.setData(new RewardInfo(prev, new java.util.HashSet<>(), 4 * spe).toByteArray());
        beacon.addTransaction(rtx);

        BlockStoreInterface store = blockStoreFailureStore("getRewardChainLength");
        assertThrows(TransientCheckException.class,
                () -> StakeService.evaluationChainlength(beacon, store));
    }

    /** A proxy whose named method throws a BlockStoreException. */
    private static BlockStoreInterface blockStoreFailureStore(String throwingMethod) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                ReadFailureIsNotAVerdictTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if (method.getName().equals(throwingMethod)) {
                        throw new net.bigtai.exception.BlockStoreException(
                                "injected store failure");
                    }
                    if (method.getName().equals("get")) {
                        return null;
                    }
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    }
                    if (method.getReturnType() == long.class) {
                        return 0L;
                    }
                    if (method.getReturnType() == int.class) {
                        return 0;
                    }
                    if (method.getReturnType() == java.util.List.class) {
                        return new java.util.ArrayList<>();
                    }
                    if (method.getReturnType() == java.util.Set.class) {
                        return new java.util.HashSet<>();
                    }
                    if (method.getReturnType() == java.util.Map.class) {
                        return new java.util.HashMap<>();
                    }
                    if (method.getName().equals("toString")) {
                        return "block-store-failure";
                    }
                    if (method.getName().equals("hashCode")) {
                        return System.identityHashCode(proxy);
                    }
                    if (method.getName().equals("equals")) {
                        return proxy == args[0];
                    }
                    return null;
                });
    }

    private static BlockStoreInterface throwingStore(String throwingMethod, Block returned) {
        return throwingStore(throwingMethod, returned, null);
    }

    /**
     * A proxy that answers {@code get} with the supplied block (or throws for a
     * hash in {@code missing}) and throws from {@code throwingMethod}.
     */
    private static BlockStoreInterface throwingStore(String throwingMethod, Block returned,
            Sha256Hash missing) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                ReadFailureIsNotAVerdictTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if (method.getName().equals(throwingMethod)) {
                        throw new IllegalStateException("injected read failure");
                    }
                    if (method.getName().equals("get")) {
                        if (missing != null && missing.equals(args[0])) {
                            throw new IllegalStateException("injected read failure");
                        }
                        return returned;
                    }
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    }
                    if (method.getReturnType() == long.class) {
                        return 0L;
                    }
                    if (method.getReturnType() == int.class) {
                        return 0;
                    }
                    if (method.getReturnType() == java.util.List.class) {
                        return new java.util.ArrayList<>();
                    }
                    if (method.getReturnType() == java.util.Set.class) {
                        return new java.util.HashSet<>();
                    }
                    if (method.getReturnType() == java.util.Map.class) {
                        return new java.util.HashMap<>();
                    }
                    if (method.getName().equals("toString")) {
                        return "throwing-store";
                    }
                    if (method.getName().equals("hashCode")) {
                        return System.identityHashCode(proxy);
                    }
                    if (method.getName().equals("equals")) {
                        return proxy == args[0];
                    }
                    return null;
                });
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
