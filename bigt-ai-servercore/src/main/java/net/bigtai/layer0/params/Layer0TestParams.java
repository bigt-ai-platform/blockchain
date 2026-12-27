package net.bigtai.layer0.params;

import java.util.EnumSet;

import java.util.Map;

import net.bigtai.core.Address;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.Utils;
import net.bigtai.params.TestParams;
import net.bigtai.script.ScriptBuilder;

/**
 * Test-network Layer 0 parameters: use the historical unit-test genesis and
 * address headers while keeping Layer 0's block-type boundary.
 */
public class Layer0TestParams extends TestParams {

    /**
     * Deterministic harness vault seed (helper/fulltest/remote.sh). The bridge
     * exemption (2026-12-19 review, item 2) is a genesis-fixed SCRIPT, so the
     * test chain must publish the script its deterministic vault key locks.
     * Override with {@code -Dbigtangle.test.vaultSeed=<hex>} when the harness
     * uses another key.
     */
    private static final String TEST_VAULT_SEED_PROPERTY = "bigtangle.test.vaultSeed";
    private static final String TEST_VAULT_SEED_DEFAULT =
            "1111111111111111111111111111111111111111111111111111111111111111";

    /**
     * Opt-in for the local L0+L1 bridge drill: enables the decentralized
     * light-client validation on the disposable test chains. Every node in the
     * drill must set the same value (it is part of the genesis digest).
     */
    public static final String BRIDGE_LIGHT_CLIENT_PROPERTY =
            "bigtangle.test.bridgeLightClient";

    /** True when the test harness opted into light-client bridge validation. */
    public static boolean bridgeLightClientRequested() {
        return Boolean.getBoolean(BRIDGE_LIGHT_CLIENT_PROPERTY);
    }

    public Layer0TestParams() {
        super();
        this.chainId = "L0";
        this.id = ID_UNITTESTNET + "-" + this.chainId;
        if (bridgeLightClientRequested()) {
            setBridgeLightClientEnabled(true);
        }
        // The harness pegs in to the L1 chains by their destination chain id;
        // consensus fee-exempts a peg-in only when the declared chain has a
        // genesis-fixed vault script, so publish the harness vault for them.
        // H3: each chain needs its OWN vault script (duplicates fail startup);
        // the harness vault key remains the ordermatch vault the drill uses.
        String vaultScript = harnessVaultScript();
        setBridgeVaultScripts(Map.of(
                chainId, distinctVaultScript("L0"),
                "ordermatch", vaultScript,
                "SOCIAL", distinctVaultScript("SOCIAL")));
    }

    /** F4: the L0 test chain also holds the vaults and validates burn-bound releases. */
    @Override
    public boolean isBridgeVaultReleaseChain() {
        return true;
    }

    /** P2PKH output script of the harness vault key, hex. */
    public static String harnessVaultScript() {
        String seed = System.getProperty(TEST_VAULT_SEED_PROPERTY, TEST_VAULT_SEED_DEFAULT);
        PQKey vaultKey = PQKey.fromPrivateKeyHex(seed.trim());
        Address vault = Address.fromHash160(new TestParams(),
                Utils.sha256hash160(vaultKey.getPubKey()));
        return Utils.HEX.encode(ScriptBuilder.createOutputScript(vault).getProgram());
    }

    /** Distinct genesis vault script for the non-harness test chains. */
    private static String distinctVaultScript(String chainTag) {
        byte[] hash = Utils.sha256hash160((TEST_VAULT_SEED_DEFAULT + ":" + chainTag)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return "76a914" + Utils.HEX.encode(hash) + "88ac";
    }

    /**
     * Same allow-set as production L0, including token creation and stablecoin
     * policy. Tests that need user data or other L1-only application types must
     * run against the L1 chain that hosts those block types.
     */
    @Override
    public EnumSet<BlockType> getAllowedBlockTypes() {
        return EnumSet.of(
                BlockType.BLOCKTYPE_INITIAL,
                BlockType.BLOCKTYPE_TRANSFER,
                BlockType.BLOCKTYPE_BEACON,
                BlockType.BLOCKTYPE_CROSSTANGLE,
                BlockType.BLOCKTYPE_STAKE,
                BlockType.BLOCKTYPE_SLASHING,
                BlockType.BLOCKTYPE_EXIT,
                BlockType.BLOCKTYPE_TOKEN_CREATION,
                BlockType.BLOCKTYPE_STABLECOIN_POLICY);
    }
}
