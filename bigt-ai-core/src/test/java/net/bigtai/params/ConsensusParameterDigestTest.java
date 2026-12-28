package net.bigtai.params;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BlockType;
import net.bigtai.crypto.pq.PQConstants;

/**
 * Phase 3: one canonical digest commits every consensus-critical parameter and
 * excludes operational settings (URLs, discovery seeds, alert credentials).
 */
class ConsensusParameterDigestTest {

    private static TestParams base() {
        return new TestParams();
    }

    private static void assertChangesDigest(String what, TestParams variant) {
        TestParams base = base();
        assertNotEquals(base.consensusDigestHex(), variant.consensusDigestHex(), what);
        assertFalse(java.util.Arrays.equals(base.consensusDigest(), variant.consensusDigest()),
                what + " digest bytes");
        assertFalse(base.consensusParameterGroupDigests()
                        .equals(variant.consensusParameterGroupDigests())
                && base.consensusDigestHex().equals(variant.consensusDigestHex()),
                what + " group digests");
    }

    @Test
    void everyConsensusFieldChangesTheDigest() {
        assertChangesDigest("slotsPerEpoch", new TestParams() {
            {
                setSlotsPerEpoch(16L);
            }
        });
        assertChangesDigest("defaultFee", new TestParams() {
            {
                setDefaultFee(2000L);
            }
        });
        assertChangesDigest("feeSchedule", new TestParams() {
            {
                setFeeSchedule(net.bigtai.core.FeeSchedule.v1());
            }
        });
        assertChangesDigest("slotIntervalMs", new TestParams() {
            {
                setSlotIntervalMs(13_000L);
            }
        });
        assertChangesDigest("singleProposer", new TestParams() {
            {
                setSingleProposer(true);
            }
        });
        assertChangesDigest("singleProposerRotationSlots", new TestParams() {
            {
                setSingleProposerRotationSlots(8L);
            }
        });
        assertChangesDigest("forkOrderLengthLead", new TestParams() {
            {
                setForkOrderLengthLead(64L);
            }
        });
        assertChangesDigest("hardeningChainlength", new TestParams() {
            {
                setHardeningChainlength(100L);
            }
        });
        assertChangesDigest("moneyFormatChainlength", new TestParams() {
            {
                setMoneyFormatChainlength(50L);
            }
        });
        assertChangesDigest("anchorChainPubKeys", new TestParams() {
            {
                setAnchorChainPubKeys(Map.of("L0", List.of("key-a")));
            }
        });
        assertChangesDigest("anchorChainSignersRequired", new TestParams() {
            {
                setAnchorChainSignersRequired(3);
            }
        });
        assertChangesDigest("bridgeVaultScripts", new TestParams() {
            {
                setBridgeVaultScripts(Map.of("L0", "76a91400"));
            }
        });
        assertChangesDigest("bridgeVaultMinAmount", new TestParams() {
            {
                setBridgeVaultMinAmount(7L);
            }
        });
        assertChangesDigest("chainId", new TestParams() {
            {
                chainId = "OTHER";
            }
        });
        assertChangesDigest("genesisTag", new TestParams() {
            @Override
            public String genesisTag() {
                return "other-genesis-tag";
            }
        });
        assertChangesDigest("genesisMintsBIG", new TestParams() {
            @Override
            public boolean genesisMintsBIG() {
                return false;
            }
        });
        assertChangesDigest("orderSettlementChain", new TestParams() {
            @Override
            public boolean orderSettlementChain() {
                return true;
            }
        });
        assertChangesDigest("orderPriceShift→BIGT", new TestParams() {
            @Override
            public Integer getOrderPriceShift(String orderBaseTokens) {
                return 1;
            }
        });
        assertChangesDigest("orderPriceShift→other token", new TestParams() {
            @Override
            public Integer getOrderPriceShift(String orderBaseTokens) {
                return BIGT_AI_TOKENID_STRING.equals(orderBaseTokens) ? 0 : 7;
            }
        });
        assertChangesDigest("allowedBlockTypes", new TestParams() {
            @Override
            public EnumSet<BlockType> getAllowedBlockTypes() {
                return EnumSet.of(BlockType.BLOCKTYPE_INITIAL, BlockType.BLOCKTYPE_TRANSFER);
            }
        });
        assertChangesDigest("maxSlotIntervalMs", new TestParams() {
            @Override
            public long getMaxSlotIntervalMs() {
                return 20_000L;
            }
        });
        assertChangesDigest("beaconClockSkewMs", new TestParams() {
            @Override
            public long getBeaconClockSkewMs() {
                return 30_000L;
            }
        });
    }

    @Test
    void bridgeBootstrapStatesAreCommittedAndPermutationInvariant() {
        Map<String, String> forward = new LinkedHashMap<>();
        forward.put("L0", "epoch:aa:bb");
        forward.put("L1", "epoch:cc:dd");
        Map<String, String> reverse = new LinkedHashMap<>();
        reverse.put("L1", "epoch:cc:dd");
        reverse.put("L0", "epoch:aa:bb");
        Map<String, String> changed = new LinkedHashMap<>();
        changed.put("L0", "epoch:aa:bb");
        changed.put("L1", "epoch:cc:ee");

        TestParams empty = new TestParams();
        TestParams a = new TestParams() {
            {
                bridgeBootstrapStates = forward;
            }
        };
        TestParams b = new TestParams() {
            {
                bridgeBootstrapStates = reverse;
            }
        };
        TestParams different = new TestParams() {
            {
                bridgeBootstrapStates = changed;
            }
        };

        assertNotEquals(empty.consensusDigestHex(), a.consensusDigestHex(),
                "bootstrap states must change the handshake digest");
        assertNotEquals(a.consensusDigestHex(), different.consensusDigestHex(),
                "different bootstrap state values must change the handshake digest");
        assertArrayEquals(a.consensusDigest(), b.consensusDigest(),
                "bootstrap state map insertion order must not affect the digest");
        assertArrayEquals(a.consensusParameterGroupDigests()
                        .get("bridge-bootstrap(bridgeBootstrapStates)"),
                b.consensusParameterGroupDigests()
                        .get("bridge-bootstrap(bridgeBootstrapStates)"));
    }

    @Test
    void operationalFieldsDoNotChangeTheDigest() {
        TestParams base = new TestParams();
        TestParams operational = new TestParams() {
            {
                dnsSeeds = new String[] { "http://different-dns.example" };
                alertSigningKey = new byte[] { 1, 2, 3, 4 };
            }

            @Override
            public String[] serverSeeds() {
                return new String[] { "http://127.0.0.1:9999" };
            }

            @Override
            public String[] registrySeeds() {
                return new String[] { "http://127.0.0.1:9998" };
            }
        };
        assertArrayEquals(base.consensusDigest(), operational.consensusDigest(),
                "URLs/discovery seeds/alert credentials are operational, not consensus");
        assertArrayEquals(base.consensusParameterGroupDigests().values().stream()
                        .toArray(byte[][]::new),
                operational.consensusParameterGroupDigests().values().stream()
                        .toArray(byte[][]::new));
    }

    @Test
    void groupDigestsAreDeterministicForMapOrder() {
        TestParams a = new TestParams();
        TestParams b = new TestParams();
        a.setAnchorChainPubKeys(Map.of("L0", List.of("b", "a")));
        b.setAnchorChainPubKeys(Map.of("L0", List.of("a", "b")));
        assertArrayEquals(a.consensusDigest(), b.consensusDigest());
        assertArrayEquals(a.consensusDigest(), new TestParams() {
            {
                setAnchorChainPubKeys(Map.of("L0", List.of("a", "b")));
            }
        }.consensusDigest());
    }

    @Test
    void snapshotRuleVersionAndModuleSetAuthorityKeyAreCommitted() {
        assertEquals(2, NetworkParameters.SNAPSHOT_RULE_VERSION);
        TestParams base = new TestParams();
        assertEquals(2, base.getSnapshotRuleVersion());
        assertEquals(PQConstants.ML_DSA_87_PUBKEY_BYTES,
                base.getModuleSetAuthorityPubkey().length);
        assertFalse(base.isModuleSetAuthorityPubkeyConfigured());

        byte[] key = new byte[PQConstants.ML_DSA_87_PUBKEY_BYTES];
        key[0] = 1;
        TestParams withKey = new TestParams();
        withKey.setModuleSetAuthorityPubkey(key);
        assertArrayEquals(key, withKey.getModuleSetAuthorityPubkey());
        assertTrue(withKey.isModuleSetAuthorityPubkeyConfigured());
        assertNotEquals(base.consensusDigestHex(), withKey.consensusDigestHex(),
                "moduleSetAuthorityPubkey must change the consensus digest");
        assertChangesDigest("snapshotRuleVersion", new TestParams() {
            @Override
            public int getSnapshotRuleVersion() {
                return 3;
            }
        });
        assertThrows(IllegalArgumentException.class,
                () -> base.setModuleSetAuthorityPubkey(new byte[10]));
    }
}
