package net.bigtai.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.params.MainNetParams;
import net.bigtai.params.NetworkParameters;

/**
 * D2 (2026-12-02): the genesis-validator list is consensus input, not local
 * configuration. Two nodes that configure different lists must derive
 * different genesis hashes, so a mismatch is refused at the P2P handshake
 * instead of splitting the mesh at the first beacon.
 */
public class GenesisValidatorGenesisHashTest {

    private static final String PUB_A = "aa".repeat(32);
    private static final String PUB_B = "bb".repeat(32);

    private static class ParamsWithChainId extends MainNetParams {
        ParamsWithChainId(String chainId) {
            super();
            this.chainId = chainId;
        }
    }

    private String previousProperty;
    private String previousLegacyProperty;

    @BeforeEach
    public void capture() {
        previousProperty = System.getProperty(GenesisValidators.PROPERTY);
        previousLegacyProperty = System.getProperty(GenesisValidators.LEGACY_PROPERTY);
        System.clearProperty(GenesisValidators.PROPERTY);
        System.clearProperty(GenesisValidators.LEGACY_PROPERTY);
    }

    @AfterEach
    public void restore() {
        restoreProperty(GenesisValidators.PROPERTY, previousProperty);
        restoreProperty(GenesisValidators.LEGACY_PROPERTY, previousLegacyProperty);
    }

    private static void restoreProperty(String name, String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }

    private static Block genesis() {
        return UtilGeneseBlock.createGenesis(new ParamsWithChainId("L0"));
    }

    @Test
    public void differentValidatorListsProduceDifferentGenesisHashes() {
        System.setProperty(GenesisValidators.PROPERTY, PUB_A + ":32000000000");
        Block a = genesis();
        System.setProperty(GenesisValidators.PROPERTY, PUB_B + ":32000000000");
        Block b = genesis();
        assertNotEquals(a.getHash(), b.getHash(),
                "the validator list must be committed to the genesis block");
    }

    @Test
    public void theSameListInAnotherOrderKeepsTheGenesisHash() {
        System.setProperty(GenesisValidators.PROPERTY, PUB_A + ":100," + PUB_B + ":200");
        Block a = genesis();
        System.setProperty(GenesisValidators.PROPERTY, PUB_B + ":200," + PUB_A + ":100");
        Block b = genesis();
        assertEquals(a.getHash(), b.getHash(),
                "list order is not consensus input; the digest sorts the entries");
    }

    @Test
    public void anUnsetListKeepsTheHistoricalGenesisHash() {
        Block unset = genesis();
        System.setProperty(GenesisValidators.PROPERTY, "");
        assertEquals(unset.getHash(), genesis().getHash(),
                "a chain that never used the mechanism must keep its genesis hash");
    }

    @Test
    public void theLegacyPropertyStillFeedsTheGenesisHash() {
        System.setProperty(GenesisValidators.PROPERTY, PUB_A + ":100");
        Block current = genesis();
        System.clearProperty(GenesisValidators.PROPERTY);
        System.setProperty(GenesisValidators.LEGACY_PROPERTY, PUB_A + ":100");
        assertEquals(current.getHash(), genesis().getHash(),
                "the pre-rename L0_ property must resolve to the same list");
    }

    @Test
    public void conflictingNewAndLegacyValuesAreRejected() {
        System.setProperty(GenesisValidators.PROPERTY, PUB_A + ":100");
        System.setProperty(GenesisValidators.LEGACY_PROPERTY, PUB_B + ":100");
        assertThrows(IllegalArgumentException.class, GenesisValidatorGenesisHashTest::genesis);
    }

    @Test
    public void digestIsStableAndEmptyWhenUnset() {
        assertEquals("", GenesisValidators.configuredDigest());
        System.setProperty(GenesisValidators.PROPERTY, PUB_A + ":100");
        String digest = GenesisValidators.configuredDigest();
        assertEquals(digest, GenesisValidators.configuredDigest());
        assertEquals(64, digest.length());
        List<GenesisValidators.Entry> entries = GenesisValidators.configured();
        assertEquals(1, entries.size());
        assertEquals(0, new java.math.BigInteger("100").compareTo(entries.get(0).amount));
    }

    @Test
    public void everyChainTypeCommitsTheSameList() {
        System.setProperty(GenesisValidators.PROPERTY, PUB_A + ":100");
        NetworkParameters l0 = new ParamsWithChainId("L0");
        NetworkParameters l1 = new ParamsWithChainId("ordermatch");
        assertNotEquals(UtilGeneseBlock.createGenesis(l0).getHash(),
                UtilGeneseBlock.createGenesis(l1).getHash(),
                "the chain id still separates chains");
        System.setProperty(GenesisValidators.PROPERTY, PUB_B + ":100");
        assertNotEquals(UtilGeneseBlock.createGenesis(l1).getHash(),
                UtilGeneseBlock.createGenesis(l0).getHash());
    }
}
