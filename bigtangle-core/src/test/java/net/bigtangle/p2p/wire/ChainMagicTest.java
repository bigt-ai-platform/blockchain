package net.bigtangle.p2p.wire;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class ChainMagicTest {

    @Test
    void knownChainsHaveDistinctFourByteMagic() {
        byte[][] all = {
                ChainMagic.forChainId("L0"),
                ChainMagic.forChainId("ordermatch"),
                ChainMagic.forChainId("SOCIAL"),
                ChainMagic.forChainId("prediction"),
                ChainMagic.forChainId("EVM"),
        };
        for (byte[] magic : all) {
            assertEquals(P2PCodec.MAGIC_SIZE, magic.length);
        }
        for (int i = 0; i < all.length; i++) {
            for (int j = i + 1; j < all.length; j++) {
                assertFalse(java.util.Arrays.equals(all[i], all[j]),
                        "magic collision between index " + i + " and " + j);
            }
        }
    }

    @Test
    void aliasesResolveToTheSameMagic() {
        assertArrayEquals(ChainMagic.ORDER, ChainMagic.forChainId("order"));
        assertArrayEquals(ChainMagic.ORDER, ChainMagic.forChainId("OrderMatch"));
        assertArrayEquals(ChainMagic.SOCIAL, ChainMagic.forChainId("social"));
    }

    @Test
    void unknownChainsDeriveDeterministically() {
        assertArrayEquals(ChainMagic.forChainId("newchain"), ChainMagic.forChainId("newchain"));
        assertFalse(java.util.Arrays.equals(
                ChainMagic.forChainId("newchain-a"), ChainMagic.forChainId("newchain-b")));
    }

    @Test
    void blankChainIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> ChainMagic.forChainId(null));
        assertThrows(IllegalArgumentException.class, () -> ChainMagic.forChainId(" "));
    }
}
