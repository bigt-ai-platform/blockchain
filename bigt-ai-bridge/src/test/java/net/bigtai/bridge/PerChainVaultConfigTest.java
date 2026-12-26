package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.data.VaultRecord;
import net.bigtai.server.service.BlockSaveService;
import net.bigtai.server.service.CacheBlockPrototypeService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;

/**
 * Item 7 (2026-12-26 review): vault custody is per bridge destination chain.
 * Each chain resolves its own public script, signing keys, threshold and
 * operator URLs, and the co-located-key guard is applied to every configured
 * vault instead of only the legacy global one.
 */
class PerChainVaultConfigTest {

    private static String hex(byte[] bytes) {
        return Utils.HEX.encode(bytes);
    }

    private static Map<String, String> genesisVaults(Script a, Script b) {
        return Map.of("chain-a", hex(a.getProgram()), "chain-b", hex(b.getProgram()));
    }

    @Test
    void eachChainUsesItsOwnMultisigScriptAndKeyMode() throws Exception {
        PQKey a1 = PQKey.createNew();
        PQKey a2 = PQKey.createNew();
        PQKey b1 = PQKey.createNew();
        PQKey b2 = PQKey.createNew();
        Script aRedeem = ScriptBuilder.createRedeemScript(2, List.of(a1, a2));
        Script bRedeem = ScriptBuilder.createRedeemScript(2, List.of(b1, b2));
        Script aScript = ScriptBuilder.createP2SHOutputScript(aRedeem);
        Script bScript = ScriptBuilder.createP2SHOutputScript(bRedeem);
        TestParams params = new TestParams() {
            @Override
            public Map<String, String> getBridgeVaultScripts() {
                return genesisVaults(aScript, bScript);
            }
        };
        BridgeConfiguration config = new BridgeConfiguration();
        config.setActive(true);
        // The global legacy vault is configured as a single key, while both
        // chains override it with their own multisig vault.
        PQKey global = PQKey.createNew();
        config.setVaultPubKeyHex(hex(global.getPubKey()));
        config.setVaultPriKeyHex(global.getPrivateKeySeedAsHex());
        config.setVaults(new LinkedHashMap<>(Map.of(
                "chain-a", chainVault(2, List.of(a1, a2), List.of(a1, a2)),
                "chain-b", chainVault(2, List.of(b1, b2), List.of(b1)))));

        BridgeService service = new BridgeService();
        set(service, "bridgeConfiguration", config);
        set(service, "networkParameters", params);

        assertArrayEquals(aScript.getProgram(), service.vaultScript("chain-a").getProgram());
        assertArrayEquals(bScript.getProgram(), service.vaultScript("chain-b").getProgram());
        assertFalse(aScript.getProgram().length == bScript.getProgram().length
                        && java.util.Arrays.equals(aScript.getProgram(), bScript.getProgram()),
                "two chains must resolve different vault scripts");
        assertTrue(service.canSignVaultRelease("chain-a"));
        assertFalse(service.canSignVaultRelease("chain-b"),
                "chain-b only holds one of two required signers");
        assertTrue(service.canAttemptVaultRelease());
    }

    @Test
    void colocatedKeyGuardAppliesPerVault() throws Exception {
        PQKey a1 = PQKey.createNew();
        PQKey a2 = PQKey.createNew();
        PQKey b1 = PQKey.createNew();
        PQKey b2 = PQKey.createNew();
        Script aScript = ScriptBuilder.createP2SHOutputScript(
                ScriptBuilder.createRedeemScript(2, List.of(a1, a2)));
        Script bScript = ScriptBuilder.createP2SHOutputScript(
                ScriptBuilder.createRedeemScript(2, List.of(b1, b2)));
        TestParams params = new TestParams() {
            @Override
            public Map<String, String> getBridgeVaultScripts() {
                return genesisVaults(aScript, bScript);
            }
        };
        BridgeConfiguration config = new BridgeConfiguration();
        config.setActive(true);
        config.setVaults(new LinkedHashMap<>(Map.of(
                "chain-a", chainVault(2, List.of(a1, a2), List.of(a1, a2)),
                "chain-b", chainVault(2, List.of(b1, b2), List.of(b1)))));
        BridgeService service = new BridgeService();
        set(service, "bridgeConfiguration", config);
        set(service, "networkParameters", params);
        Method guard = BridgeService.class.getDeclaredMethod("validateColocatedVaultKeys");
        guard.setAccessible(true);
        InvocationTargetException failure = assertThrows(InvocationTargetException.class,
                () -> guard.invoke(service),
                "holding both chain-a keys on one host must refuse startup");
        assertTrue(String.valueOf(failure.getCause().getMessage()).contains("chain chain-a"),
                "the guard must name the offending chain: " + failure.getCause().getMessage());

        config.setAllowColocatedVaultKeys(true);
        guard.invoke(service);
    }

    @Test
    void envLowercasedPerChainMapResolvesTwoChainCustody() throws Exception {
        // Spring Boot lowercases env-var map keys (BRIDGE_VAULTS_SOCIAL_* binds
        // "social"); chain ids include uppercase SOCIAL. One L0 mesh must still
        // resolve and sign custody for both destination chains.
        PQKey order1 = PQKey.createNew();
        PQKey order2 = PQKey.createNew();
        PQKey social1 = PQKey.createNew();
        PQKey social2 = PQKey.createNew();
        Script orderScript = ScriptBuilder.createP2SHOutputScript(
                ScriptBuilder.createRedeemScript(2, List.of(order1, order2)));
        Script socialScript = ScriptBuilder.createP2SHOutputScript(
                ScriptBuilder.createRedeemScript(2, List.of(social1, social2)));
        TestParams params = new TestParams() {
            @Override
            public Map<String, String> getBridgeVaultScripts() {
                return Map.of("ordermatch", hex(orderScript.getProgram()),
                        "SOCIAL", hex(socialScript.getProgram()));
            }
        };
        BridgeConfiguration config = new BridgeConfiguration();
        config.setActive(true);
        // Simulate env-bound keys lowercased by Spring Boot, with one operator
        // key per chain on this node (neither node holds M keys for a chain).
        Map<String, BridgeConfiguration.ChainVault> vaults = new LinkedHashMap<>();
        vaults.put("ordermatch", chainVault(2, List.of(order1, order2), List.of(order1)));
        vaults.put("social", chainVault(2, List.of(social1, social2), List.of()));
        config.setVaults(vaults);

        BridgeService service = new BridgeService();
        set(service, "bridgeConfiguration", config);
        set(service, "networkParameters", params);

        assertArrayEquals(orderScript.getProgram(),
                service.vaultScript("ordermatch").getProgram());
        assertArrayEquals(socialScript.getProgram(), service.vaultScript("SOCIAL").getProgram(),
                "a lowercased env map key must resolve the uppercase SOCIAL chain id");
        assertFalse(java.util.Arrays.equals(service.vaultScript("ordermatch").getProgram(),
                service.vaultScript("SOCIAL").getProgram()));
        assertArrayEquals(service.vaultScript("SOCIAL").getProgram(),
                service.vaultScriptForChain("SOCIAL").getProgram());
        assertFalse(service.canSignVaultRelease("ordermatch"),
                "two-of-two requires a second operator key");
        assertFalse(service.canSignVaultRelease("SOCIAL"));
        assertTrue(service.canAttemptVaultRelease(),
                "an operator holding one key for either chain can participate");
    }

    private static final String TOKEN_HEX =
            Utils.HEX.encode(NetworkParameters.BIGT_AI_TOKENID);

    private record SeededChain(String chainId, AnchorRecord anchor,
            LayerAnchor.AnchorBurn burn) {
    }

    private static SeededChain seedChain(TestBridgeStore fake, TestParams params,
            String chainId, Script vaultScript, long amount) throws Exception {
        Address vaultAddress = Address.fromP2SHScript(params, vaultScript);
        Address recipient = Address.fromHash160(params, PQKey.createNew().getPubKeyHash());
        Transaction pegInTx = new Transaction(params);
        pegInTx.addOutput(Coin.valueOf(amount, NetworkParameters.BIGT_AI_TOKENID), vaultAddress);
        Block pegInBlock = Block.setBlock7(params,
                Sha256Hash.of(("pegin-prev-" + chainId).getBytes()),
                Sha256Hash.of(("pegin-branch-" + chainId).getBytes()),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        pegInBlock.addTransaction(pegInTx);
        pegInBlock.invalidateTransactionHashes();
        Sha256Hash pegInBlockHash = pegInBlock.getHash();
        Sha256Hash vaultTxHash = pegInTx.getHash();

        UTXO vaultOutput = new UTXO();
        vaultOutput.setBlockHash(pegInBlockHash);
        vaultOutput.setHash(vaultTxHash);
        vaultOutput.setIndex(0);
        vaultOutput.setValue(Coin.valueOf(amount, NetworkParameters.BIGT_AI_TOKENID));
        vaultOutput.setTokenid(TOKEN_HEX);
        vaultOutput.setAddress(vaultAddress.toBase58());
        vaultOutput.setScript(vaultScript);
        vaultOutput.setConfirmed(true);
        vaultOutput.setSpent(false);

        fake.blocks.put(pegInBlockHash, pegInBlock);
        fake.confirmedBlocks.add(pegInBlockHash);
        fake.outputs.put(pegInBlockHash + ":" + vaultTxHash + ":0", vaultOutput);
        fake.vaults.add(new VaultRecord(chainId, Sha256Hash.of(("source-" + chainId).getBytes()),
                0, pegInBlockHash, amount, TOKEN_HEX, "owner", false));

        String vaultRef = VaultReleaseInfo.canonicalVaultRef(pegInBlockHash, 0L);
        LayerAnchor.AnchorBurn burn = new LayerAnchor.AnchorBurn(
                vaultRef, recipient.toBase58(), amount, TOKEN_HEX);
        AnchorRecord anchor = new AnchorRecord(chainId,
                Sha256Hash.of(("head-" + chainId).getBytes()), 9L,
                Sha256Hash.of(("root-" + chainId).getBytes()), "sig",
                Sha256Hash.of(("anchor-block-" + chainId).getBytes()), true);
        anchor.setBurnJson(AnchorBurnList.toJson(List.of(burn)));
        fake.anchors.put(anchor.getBlockHash(), anchor);
        return new SeededChain(chainId, anchor, burn);
    }

    private static final class FakePrototype extends CacheBlockPrototypeService {
        private final NetworkParameters params;

        FakePrototype(NetworkParameters params) {
            this.params = params;
        }

        @Override
        public Block getBlockPrototype(BlockStoreInterface store) {
            return Block.setBlock7(params,
                    Sha256Hash.of(("proto-prev-" + System.nanoTime()).getBytes()),
                    Sha256Hash.of(("proto-branch-" + System.nanoTime()).getBytes()),
                    BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        }
    }

    private static BridgeConfiguration operatorConfig(
            BridgeConfiguration.ChainVault chainA, BridgeConfiguration.ChainVault chainB) {
        BridgeConfiguration config = new BridgeConfiguration();
        config.setActive(true);
        config.setRequireFinality(false);
        config.setVaults(new LinkedHashMap<>(Map.of("chain-a", chainA, "chain-b", chainB)));
        return config;
    }

    private static BridgeService releaseService(TestParams params, BridgeConfiguration config)
            throws Exception {
        BridgeService service = new BridgeService();
        set(service, "bridgeConfiguration", config);
        set(service, "networkParameters", params);
        set(service, "anchorConfiguration", new AnchorConfiguration());
        set(service, "blockSaveService", new BlockSaveService());
        set(service, "cacheBlockPrototypeService", new FakePrototype(params));
        return service;
    }

    @Test
    void twoChainsSignAndCombineReleasesWithTheirOwnCustodyKeys() throws Exception {
        PQKey a1 = PQKey.createNew();
        PQKey a2 = PQKey.createNew();
        PQKey b1 = PQKey.createNew();
        PQKey b2 = PQKey.createNew();
        Script aScript = ScriptBuilder.createP2SHOutputScript(
                ScriptBuilder.createRedeemScript(2, List.of(a1, a2)));
        Script bScript = ScriptBuilder.createP2SHOutputScript(
                ScriptBuilder.createRedeemScript(2, List.of(b1, b2)));
        TestParams params = new TestParams() {
            @Override
            public Map<String, String> getBridgeVaultScripts() {
                return Map.of("chain-a", hex(aScript.getProgram()),
                        "chain-b", hex(bScript.getProgram()));
            }
        };
        TestBridgeStore fake = new TestBridgeStore();
        fake.params = params;
        SeededChain a = seedChain(fake, params, "chain-a", aScript, 125_000L);
        SeededChain b = seedChain(fake, params, "chain-b", bScript, 340_000L);

        Map<String, BridgeConfiguration.ChainVault> vaults = new LinkedHashMap<>();
        vaults.put("chain-a", chainVault(2, List.of(a1, a2), List.of()));
        vaults.put("chain-b", chainVault(2, List.of(b1, b2), List.of()));
        BridgeConfiguration coordinatorConfig = new BridgeConfiguration();
        coordinatorConfig.setActive(true);
        coordinatorConfig.setRequireFinality(false);
        coordinatorConfig.setVaults(vaults);
        BridgeService coordinator = releaseService(params, coordinatorConfig);

        BridgeService opA1 = releaseService(params, operatorConfig(
                chainVault(2, List.of(a1, a2), List.of(a1)),
                chainVault(2, List.of(b1, b2), List.of())));
        BridgeService opA2 = releaseService(params, operatorConfig(
                chainVault(2, List.of(a1, a2), List.of(a2)),
                chainVault(2, List.of(b1, b2), List.of())));
        BridgeService opB1 = releaseService(params, operatorConfig(
                chainVault(2, List.of(a1, a2), List.of()),
                chainVault(2, List.of(b1, b2), List.of(b1))));
        BridgeService opB2 = releaseService(params, operatorConfig(
                chainVault(2, List.of(a1, a2), List.of()),
                chainVault(2, List.of(b1, b2), List.of(b2))));

        VaultReleaseRequest requestA = coordinator.buildVaultReleaseRequest(
                a.anchor(), a.burn(), fake.proxy());
        VaultReleaseRequest requestB = coordinator.buildVaultReleaseRequest(
                b.anchor(), b.burn(), fake.proxy());
        assertFalse(requestA.getTxDigest().equals(requestB.getTxDigest()),
                "two chains must derive distinct release transactions");
        assertEquals("chain-a", requestA.getChainId());
        assertEquals("chain-b", requestB.getChainId());

        VaultReleasePartialSignature pA1 = opA1.signVaultReleaseRequest(requestA, fake.proxy());
        VaultReleasePartialSignature pA2 = opA2.signVaultReleaseRequest(requestA, fake.proxy());
        VaultReleasePartialSignature pB1 = opB1.signVaultReleaseRequest(requestB, fake.proxy());
        VaultReleasePartialSignature pB2 = opB2.signVaultReleaseRequest(requestB, fake.proxy());
        Transaction txA = coordinator.combineVaultRelease(
                requestA, List.of(pA1, pA2), fake.proxy());
        Transaction txB = coordinator.combineVaultRelease(
                requestB, List.of(pB1, pB2), fake.proxy());
        assertEquals(1, txA.getInputs().size());
        assertEquals(1, txB.getInputs().size());
        assertFalse(java.util.Arrays.equals(
                txA.getInputs().get(0).getScriptSig().getProgram(),
                txB.getInputs().get(0).getScriptSig().getProgram()),
                "each chain release must be signed by its own custody keys");
        assertThrows(Exception.class,
                () -> opB1.signVaultReleaseRequest(requestA, fake.proxy()),
                "a chain-b operator holds no chain-a custody key");
    }

    private static BridgeConfiguration.ChainVault chainVault(int m, List<PQKey> publicKeys,
            List<PQKey> privateKeys) {
        BridgeConfiguration.ChainVault chain = new BridgeConfiguration.ChainVault();
        chain.setVaultPubKeyHexList(publicKeys.stream().map(k -> hex(k.getPubKey())).toList());
        chain.setVaultPriKeyHexList(privateKeys.stream()
                .map(PQKey::getPrivateKeySeedAsHex).toList());
        chain.setVaultM(m);
        return chain;
    }

    private static void set(Object target, String field, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }
}
