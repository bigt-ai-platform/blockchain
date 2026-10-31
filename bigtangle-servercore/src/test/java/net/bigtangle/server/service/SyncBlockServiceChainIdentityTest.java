package net.bigtangle.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtangle.core.Block;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.params.MainNetParams;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.params.TestParams;

/**
 * Chain identity: a peer is only reward-synced when it serves the genesis THIS
 * store holds. The identity used to be derived from the current network
 * parameters, so a chain whose genesis was minted by a ceremony CSV or an L1
 * bootstrap preset looked foreign to its own peers — the lagging node skipped
 * every sync ("does not serve our genesis") and could never catch up.
 */
class SyncBlockServiceChainIdentityTest {

    @Test
    void chainIdentityIsTheStoredGenesisNotOneDerivedFromCurrentParameters() {
        NetworkParameters mainnet = new MainNetParams();
        Block stored = UtilGeneseBlock.createGenesis(new TestParams());
        Sha256Hash derived = UtilGeneseBlock.createGenesis(mainnet).getHash();
        assertNotEquals(derived, stored.getHash(), "precondition: another chain's genesis");

        assertEquals(stored.getHash(),
                SyncBlockService.genesisIdentity(mainnet, List.of(stored.bitcoinSerialize())));
    }

    /**
     * The prod L0 mesh runs every node on :8082. Self-identity must compare the
     * full URL, not the port: the old port check made every peer look like
     * "self", so a forked/lagging node never fetched a missing block by hash.
     */
    @Test
    void selfRequesterIdentityIsNotTheSharedPort() {
        assertFalse(SyncBlockService.isSelfRequester("http://10.0.0.2:8082", null),
                "peers-only discovery must be usable when no self URL is configured");
        assertTrue(SyncBlockService.isSelfRequester("http://10.0.0.1:8082/", "http://10.0.0.1:8082"));
        assertFalse(SyncBlockService.isSelfRequester("http://10.0.0.2:8082", "http://10.0.0.1:8082"),
                "a peer on the same port is still a peer");
    }

    @Test
    void chainlessNodeFallsBackToTheDerivedGenesis() {
        NetworkParameters mainnet = new MainNetParams();
        Sha256Hash derived = UtilGeneseBlock.createGenesis(mainnet).getHash();
        assertEquals(derived, SyncBlockService.genesisIdentity(mainnet, List.of()));
        assertEquals(derived, SyncBlockService.genesisIdentity(mainnet, null));
        assertEquals(derived, SyncBlockService.genesisIdentity(mainnet, List.of(new byte[] { 1, 2, 3 })),
                "unparseable stored bytes must not break identity");
    }
}
