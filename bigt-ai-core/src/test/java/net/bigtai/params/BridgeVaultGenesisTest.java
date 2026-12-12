package net.bigtai.params;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.UtilGeneseBlock;

/**
 * Item 2 (2026-12-19 review): the bridge vault scripts decide which
 * CROSSTANGLE blocks are protocol messages, so they are consensus input. Two
 * nodes with different vault scripts must derive different genesis hashes and
 * be refused at the handshake instead of disagreeing about a peg-in later.
 */
class BridgeVaultGenesisTest {

    @Test
    void anUnsetVaultKeepsTheHistoricalGenesis() {
        TestParams base = new TestParams();
        TestParams other = new TestParams();
        assertEquals("", base.bridgeVaultDigest());
        assertEquals(UtilGeneseBlock.createGenesis(base).getHash(),
                UtilGeneseBlock.createGenesis(other).getHash());
    }

    @Test
    void aConfiguredVaultChangesTheGenesisHash() {
        TestParams base = new TestParams();
        TestParams withVault = new TestParams();
        withVault.setBridgeVaultScripts(Map.of("L1", "51"));
        assertNotEquals(UtilGeneseBlock.createGenesis(base).getHash(),
                UtilGeneseBlock.createGenesis(withVault).getHash(),
                "the vault script must be committed by the genesis hash");
    }

    @Test
    void twoNodesWithTheSameVaultAgree() {
        TestParams a = new TestParams();
        TestParams b = new TestParams();
        a.setBridgeVaultScripts(Map.of("L1", "51", "L2", "52"));
        b.setBridgeVaultScripts(Map.of("L2", "52", "L1", "51"));
        assertEquals(a.bridgeVaultDigest(), b.bridgeVaultDigest(),
                "map order must not change the digest");
        assertEquals(UtilGeneseBlock.createGenesis(a).getHash(),
                UtilGeneseBlock.createGenesis(b).getHash());
    }

    @Test
    void aDifferentVaultOrMinimumChangesTheDigest() {
        TestParams a = new TestParams();
        TestParams b = new TestParams();
        TestParams c = new TestParams();
        a.setBridgeVaultScripts(Map.of("L1", "51"));
        b.setBridgeVaultScripts(Map.of("L1", "52"));
        c.setBridgeVaultScripts(Map.of("L1", "51"));
        c.setBridgeVaultMinAmount(1_000L);
        assertNotEquals(a.bridgeVaultDigest(), b.bridgeVaultDigest());
        assertNotEquals(a.bridgeVaultDigest(), c.bridgeVaultDigest());
        assertTrue(a.bridgeVaultDigest().length() > 0);
    }
}
