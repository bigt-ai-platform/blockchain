package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.BridgeValidatorSetCommitment;
import net.bigtai.core.GenesisValidators;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.StakeWeights;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.PrunedHistoryException;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

public class BridgeBootstrapSupportTest {

    @Test
    public void specMatchesRawGenesisValidatorWeights() throws Exception {
        String previous = System.getProperty(GenesisValidators.PROPERTY);
        String pubA = "0200000000000000000000000000000000000000000000000000000000000000a1";
        String pubB = "0200000000000000000000000000000000000000000000000000000000000000b2";
        BigInteger huge = new BigInteger("123456789012345678901234567890");
        try {
            BigInteger small = StakeWeights.MIN_STAKE.add(BigInteger.valueOf(7));
            System.setProperty(GenesisValidators.PROPERTY,
                    pubA + ":" + huge + "," + pubB + ":" + small);
            TestParams params = new TestParams();
            String spec = BridgeBootstrapSupport.currentChainSpec(params);
            String[] parts = spec.split(":", 3);
            assertEquals(3, parts.length);
            assertEquals("0", parts[0]);
            assertEquals(UtilGeneseBlock.createGenesis(params).getHash().toString(), parts[1]);
            List<BridgeValidatorSetCommitment.Entry> entries = List.of(
                    new BridgeValidatorSetCommitment.Entry(Utils.HEX.decode(pubA),
                            StakeService.effectiveBalance(huge)),
                    new BridgeValidatorSetCommitment.Entry(Utils.HEX.decode(pubB),
                            StakeWeights.effectiveBalance(small)));
            assertArrayEquals(BridgeValidatorSetCommitment.encode(entries),
                    Utils.HEX.decode(parts[2]));
        } finally {
            restoreGenesisValidators(previous);
        }
    }

    @Test
    public void moreThanSixtyFourConfiguredGenesisValidatorsProducesConsensusCappedSnapshot()
            throws Exception {
        String previous = System.getProperty(GenesisValidators.PROPERTY);
        try {
            StringBuilder csv = new StringBuilder();
            for (int i = 1; i <= 65; i++) {
                String pub = String.format("%064x", i);
                if (i > 1) {
                    csv.append(',');
                }
                csv.append(pub).append(':')
                        .append(StakeWeights.MIN_STAKE.add(BigInteger.valueOf(i)));
            }
            System.setProperty(GenesisValidators.PROPERTY, csv.toString());
            TestParams params = new TestParams();

            List<StakeRecord> seeds = new ArrayList<>();
            for (GenesisValidators.Entry entry : GenesisValidators.configured()) {
                StakeRecord seed = new StakeRecord(entry.pubkey, entry.amount, new byte[0]);
                seed.setActivatedEpoch(0L);
                seeds.add(seed);
            }
            List<StakeRecord> consensusSet = StakeWeights.capActiveValidators(seeds);
            assertEquals(65, consensusSet.size(),
                    "65 configured genesis validators fit the 1,024-seat consensus maximum");
            byte[] expected = BridgeValidatorSetCommitment.encode(
                    BridgeValidatorSetCommitment.fromStakeRecords(consensusSet));

            String configOnly = BridgeBootstrapSupport.currentChainSpec(params);
            assertEquals("0", configOnly.split(":", 3)[0]);
            assertEquals(UtilGeneseBlock.createGenesis(params).getHash().toString(),
                    configOnly.split(":", 3)[1]);
            assertArrayEquals(expected, Utils.HEX.decode(configOnly.split(":", 3)[2]),
                    "65 configured genesis validators must emit all 65 entries, "
                            + "not throw");

            BlockStoreInterface store = activeSetStore(consensusSet);
            String storeBacked = BridgeBootstrapSupport.currentChainSpec(params, store);
            assertEquals(configOnly, storeBacked,
                    "the store-backed endpoint spec must match the consensus genesis snapshot");
        } finally {
            restoreGenesisValidators(previous);
        }
    }

    @Test
    public void storeBackedGenesisSpecUsesStoreActiveSetNotRawConfiguration() throws Exception {
        String previous = System.getProperty(GenesisValidators.PROPERTY);
        try {
            String pubA = String.format("%064x", 0xa1);
            String pubB = String.format("%064x", 0xb2);
            System.setProperty(GenesisValidators.PROPERTY,
                    pubA + ":" + StakeWeights.MIN_STAKE.add(BigInteger.valueOf(100))
                            + "," + pubB + ":" + StakeWeights.MIN_STAKE.add(BigInteger.valueOf(200)));
            TestParams params = new TestParams();
            // Consensus says only pubA is active at genesis (for example pubB
            // exited on the branch); the endpoint must follow consensus.
            List<StakeRecord> active = List.of(seed(pubA, 100L));
            BlockStoreInterface store = activeSetStore(active);
            String spec = BridgeBootstrapSupport.currentChainSpec(params, store);
            assertArrayEquals(BridgeValidatorSetCommitment.encode(
                            BridgeValidatorSetCommitment.fromStakeRecords(active)),
                    Utils.HEX.decode(spec.split(":", 3)[2]));
        } finally {
            restoreGenesisValidators(previous);
        }
    }

    @Test
    public void checkpointSpecDerivesCheckpointHashAndValidatorSetInExistingFormat()
            throws Exception {
        TestParams params = new TestParams();
        long epoch = 3L;
        long chainlength = epoch * params.getSlotsPerEpoch();
        List<StakeRecord> active = List.of(
                seed(String.format("%064x", 0x11), 1_000L),
                seed(String.format("%064x", 0x22), 2_000L));
        Sha256Hash prevReward = Sha256Hash.of("checkpoint-prev-reward".getBytes());
        RewardInfo rewardInfo = new RewardInfo(prevReward, new HashSet<>(), chainlength);
        rewardInfo.setValidatorSetHash(BridgeValidatorSetCommitment.hashStakeRecords(active));
        Block boundary = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction rewardTx = new Transaction(params);
        rewardTx.setDataClassName("RewardInfo");
        rewardTx.setData(rewardInfo.toByteArray());
        boundary.addTransaction(rewardTx);
        TXReward checkpointReward = new TXReward();
        checkpointReward.setBlockHash(boundary.getHash());
        checkpointReward.setChainLength(chainlength);

        BlockStoreInterface store = checkpointStore(params, epoch, chainlength, boundary,
                checkpointReward, prevReward, active, epoch);

        String spec = BridgeBootstrapSupport.checkpointSpec(params, store, epoch);
        String[] parts = spec.split(":", 3);
        assertEquals(3, parts.length);
        assertEquals(String.valueOf(epoch), parts[0]);
        assertEquals(boundary.getHash().toString(), parts[1]);
        assertArrayEquals(BridgeValidatorSetCommitment.encode(
                        BridgeValidatorSetCommitment.fromStakeRecords(active)),
                Utils.HEX.decode(parts[2]));

        assertEquals(spec, BridgeBootstrapSupport.specForRequest(params, store,
                ("{\"epoch\":" + epoch + "}").getBytes(StandardCharsets.UTF_8)));
        BlockStoreInterface genesisStore = activeSetStore(active);
        String genesisSpec = BridgeBootstrapSupport.currentChainSpec(params, genesisStore);
        assertEquals("0", genesisSpec.split(":", 3)[0]);
        String genesisFromEmptyBody = BridgeBootstrapSupport.specForRequest(params,
                genesisStore, "{}".getBytes(StandardCharsets.UTF_8));
        assertEquals(genesisSpec, genesisFromEmptyBody,
                "an empty request must keep the epoch-0 genesis bootstrap unchanged");
        assertEquals(genesisSpec,
                BridgeBootstrapSupport.specForRequest(params, genesisStore,
                        "{\"epoch\":0}".getBytes(StandardCharsets.UTF_8)));

        assertThrows(IllegalArgumentException.class, () -> BridgeBootstrapSupport.specForRequest(
                params, store, "{\"epoch\":-1}".getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class, () -> BridgeBootstrapSupport.specForRequest(
                params, store,
                ("{\"epoch\":" + epoch + ",\"latestFinalized\":true}")
                        .getBytes(StandardCharsets.UTF_8)));
        BlockStoreInterface noFinalityStore = checkpointStore(params, epoch, chainlength,
                boundary, checkpointReward, prevReward, active, null);
        assertThrows(IllegalStateException.class, () -> BridgeBootstrapSupport.specForRequest(
                params, noFinalityStore,
                "{\"latestFinalized\":true}".getBytes(StandardCharsets.UTF_8)),
                "a chain with no confirmed tip yet cannot derive a finalized recovery checkpoint");
    }

    @Test
    public void explicitEpochBootstrapRejectsAnUnfinalizedCheckpoint() throws Exception {
        TestParams params = new TestParams();
        long finalizedEpoch = 3L;
        long requestedEpoch = 4L;
        long chainlength = finalizedEpoch * params.getSlotsPerEpoch();
        List<StakeRecord> active = List.of(seed(String.format("%064x", 0x33), 1_000L));
        Sha256Hash prevReward = Sha256Hash.of("unfinalized-checkpoint-prev".getBytes());
        RewardInfo rewardInfo = new RewardInfo(prevReward, new HashSet<>(), chainlength);
        rewardInfo.setValidatorSetHash(BridgeValidatorSetCommitment.hashStakeRecords(active));
        Block boundary = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction rewardTx = new Transaction(params);
        rewardTx.setDataClassName("RewardInfo");
        rewardTx.setData(rewardInfo.toByteArray());
        boundary.addTransaction(rewardTx);
        TXReward checkpointReward = new TXReward();
        checkpointReward.setBlockHash(boundary.getHash());
        checkpointReward.setChainLength(chainlength);
        BlockStoreInterface store = checkpointStore(params, finalizedEpoch, chainlength,
                boundary, checkpointReward, prevReward, active, finalizedEpoch);

        IllegalStateException rejected = assertThrows(IllegalStateException.class,
                () -> BridgeBootstrapSupport.specForRequest(params, store,
                        ("{\"epoch\":" + requestedEpoch + "}")
                                .getBytes(StandardCharsets.UTF_8)));
        assertTrue(rejected.getMessage().contains("not finalized"),
                "an explicit epoch above the finalized checkpoint must be refused: "
                        + rejected.getMessage());
    }

    @Test
    public void checkpointBootstrapRejectsBelowFloorEpochAndAllowsFloorBoundary()
            throws Exception {
        TestParams params = new TestParams();
        long epoch = 3L;
        long chainlength = epoch * params.getSlotsPerEpoch();
        List<StakeRecord> active = List.of(seed(String.format("%064x", 0x44), 1_000L));
        Sha256Hash prevReward = Sha256Hash.of("floor-checkpoint-prev".getBytes());
        RewardInfo rewardInfo = new RewardInfo(prevReward, new HashSet<>(), chainlength);
        rewardInfo.setValidatorSetHash(BridgeValidatorSetCommitment.hashStakeRecords(active));
        Block boundary = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction rewardTx = new Transaction(params);
        rewardTx.setDataClassName("RewardInfo");
        rewardTx.setData(rewardInfo.toByteArray());
        boundary.addTransaction(rewardTx);
        TXReward checkpointReward = new TXReward();
        checkpointReward.setBlockHash(boundary.getHash());
        checkpointReward.setChainLength(chainlength);
        BlockStoreInterface base = checkpointStore(params, epoch, chainlength, boundary,
                checkpointReward, prevReward, active, epoch);
        byte[] body = ("{\"epoch\":" + epoch + "}").getBytes(StandardCharsets.UTF_8);

        String retained = BridgeBootstrapSupport.specForRequest(params,
                withPruneFloor(base, chainlength), body);
        assertTrue(retained.startsWith(epoch + ":"),
                "a checkpoint at the floor boundary must remain readable: " + retained);

        PrunedHistoryException below = assertThrows(PrunedHistoryException.class,
                () -> BridgeBootstrapSupport.specForRequest(params,
                        withPruneFloor(base, chainlength + 1L), body));
        assertEquals("pruned history: bridge epoch " + epoch + " is below retained floor "
                + (chainlength + 1L), below.getMessage());
    }

    private static BlockStoreInterface withPruneFloor(BlockStoreInterface delegate, long floor) {
        byte[] floorBytes = ByteBuffer.allocate(8).putLong(floor).array();
        return (BlockStoreInterface) Proxy.newProxyInstance(
                BridgeBootstrapSupportTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    if ("getPosState".equals(method.getName())
                            && args != null && args.length == 2
                            && "prune".equals(args[0]) && "blocks".equals(args[1])) {
                        return floorBytes;
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    @Test
    public void retainedBootstrapRequestListsSegmentsAndValidatesArguments() throws Exception {
        TestParams params = new TestParams();
        BlockStoreInterface store = activeSetStore(List.of());
        String spec = "0:" + Sha256Hash.of("retained-0".getBytes()) + ":11"
                + "|5:" + Sha256Hash.of("retained-5".getBytes()) + ":22";
        BridgeRetainedBootstrapProviderRegistry.register((p, s, chainId) -> {
            assertEquals("L0", chainId);
            return spec;
        });
        try {
            assertEquals(spec, BridgeBootstrapSupport.specForRequest(params, store,
                            "{\"sourceChainId\":\"L0\",\"retained\":true}"
                                    .getBytes(StandardCharsets.UTF_8)),
                    "the retained request must return the provider's full list");
            assertThrows(IllegalArgumentException.class,
                    () -> BridgeBootstrapSupport.specForRequest(params, store,
                            "{\"retained\":true}".getBytes(StandardCharsets.UTF_8)),
                    "a retained listing requires a source chain id");
            assertThrows(IllegalArgumentException.class,
                    () -> BridgeBootstrapSupport.specForRequest(params, store,
                            "{\"sourceChainId\":\"L0\",\"retained\":true,\"epoch\":1}"
                                    .getBytes(StandardCharsets.UTF_8)),
                    "a retained listing cannot be combined with an epoch request");
        } finally {
            BridgeRetainedBootstrapProviderRegistry.clear();
        }
    }

    private static StakeRecord seed(String pubkeyHex, long amount) {
        StakeRecord record = new StakeRecord(Utils.HEX.decode(pubkeyHex),
                StakeWeights.MIN_STAKE.add(BigInteger.valueOf(amount)), new byte[0]);
        record.setActivatedEpoch(0L);
        return record;
    }

    private static void restoreGenesisValidators(String previous) {
        if (previous == null) {
            System.clearProperty(GenesisValidators.PROPERTY);
        } else {
            System.setProperty(GenesisValidators.PROPERTY, previous);
        }
    }

    private static BlockStoreInterface activeSetStore(List<StakeRecord> active) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                BridgeBootstrapSupportTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getActiveStakeDepositsOnAncestryAtPosition":
                            return active;
                        case "getRewardConfirmedAtHeight":
                            return null;
                        case "get":
                            return null;
                        case "toString":
                            return "BootstrapActiveSetStore";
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
                            return null;
                    }
                });
    }

    private static BlockStoreInterface checkpointStore(TestParams params, long epoch,
            long chainlength, Block boundary, TXReward checkpointReward,
            Sha256Hash prevReward, List<StakeRecord> active, Long finalizedEpoch) {
        Block tipBlock = null;
        TXReward tipReward = null;
        Sha256Hash tipHash = null;
        byte[] fold = null;
        if (finalizedEpoch != null) {
            long tipChainlength = chainlength + 1;
            RewardInfo tipInfo = new RewardInfo(boundary.getHash(), new HashSet<>(),
                    tipChainlength);
            tipBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                    BlockType.BLOCKTYPE_BEACON.name(), tipChainlength, 0);
            Transaction tipTx = new Transaction(params);
            tipTx.setDataClassName("RewardInfo");
            tipTx.setData(tipInfo.toByteArray());
            tipBlock.addTransaction(tipTx);
            tipHash = tipBlock.getHash();
            tipReward = new TXReward();
            tipReward.setBlockHash(tipHash);
            tipReward.setChainLength(tipChainlength);
            fold = ("V|2\nH|" + tipHash + "|" + tipChainlength + "|" + finalizedEpoch
                    + "|" + finalizedEpoch + "|1\nG|1\n").getBytes(StandardCharsets.UTF_8);
        }
        final Block finalTipBlock = tipBlock;
        final TXReward finalTipReward = tipReward;
        final Sha256Hash finalTipHash = tipHash;
        final byte[] finalFold = fold;
        final String foldKey = finalTipHash == null ? null
                : "fold_" + Utils.HEX.encode(finalTipHash.getBytes());
        return (BlockStoreInterface) Proxy.newProxyInstance(
                BridgeBootstrapSupportTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getRewardConfirmedAtHeight":
                            return ((Number) args[0]).longValue() == chainlength
                                    ? checkpointReward : null;
                        case "get":
                            if (boundary.getHash().equals(args[0])) {
                                return boundary;
                            }
                            return finalTipHash != null && finalTipHash.equals(args[0])
                                    ? finalTipBlock : null;
                        case "getActiveStakeDepositsOnAncestryAtPosition":
                            if (((Number) args[0]).longValue() == epoch
                                    && prevReward.equals(args[1])
                                    && ((Number) args[2]).longValue() == chainlength - 1) {
                                return active;
                            }
                            return List.of();
                        case "getMaxConfirmedReward":
                            return finalTipReward;
                        case "getPosState":
                            return finalFold != null && "ancckpt".equals(args[0])
                                    && foldKey.equals(args[1]) ? finalFold : null;
                        case "toString":
                            return "BootstrapCheckpointStore";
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
                            return null;
                    }
                });
    }
}
