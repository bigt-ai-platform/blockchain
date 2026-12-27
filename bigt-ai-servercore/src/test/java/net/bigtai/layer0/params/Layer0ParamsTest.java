package net.bigtai.layer0.params;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import net.bigtai.core.BlockType;

class Layer0ParamsTest {

    @Test
    void layer0AllowsSettlementAndStablecoinIssuanceOnly() {
        Layer0Params params = new Layer0Params();
        // Core settlement types plus stablecoin issuance/policy.
        assertTrue(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_INITIAL));
        assertTrue(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_TRANSFER));
        assertTrue(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_BEACON));
        assertTrue(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_CROSSTANGLE));
        assertTrue(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_STAKE));
        assertTrue(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_SLASHING));
        assertTrue(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_EXIT));
        assertTrue(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_TOKEN_CREATION));
        assertTrue(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_STABLECOIN_POLICY));
        // Application payload types are L1 concerns.
        assertFalse(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_USERDATA));
        assertFalse(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_FILE));
        assertFalse(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_GOVERNANCE));
        // L1-only action types stay outside the settlement allow-set.
        assertFalse(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_ORDER_OPEN));
        assertFalse(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_EVM_DEPLOY));
        assertFalse(params.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_SECURITY_ACTION));
    }

    @Test
    void productionLayer0UsesV1FeeScheduleButLegacyTestHarnessStaysFlat() {
        Layer0Params params = new Layer0Params();
        assertTrue(params.isFeeScheduleActive());
        assertEquals(500_000L, params.getFeeSchedule().getBaseFee());
        assertEquals(10_000L, params.getFeeSchedule().getFeeRatePerKb());
        assertFalse(new Layer0TestParams().isFeeScheduleActive(),
                "legacy unit-test chains keep flat 1000-unit acceptance");
    }

    @Test
    void testHarnessMatchesProductionL0() {
        // The test harness must not widen L0's consensus surface: tests that
        // need L1-only block types run against the L1 chain instead.
        assertEquals(new Layer0Params().getAllowedBlockTypes(),
                new Layer0TestParams().getAllowedBlockTypes());
    }

    @Test
    void chainIdParticipatesInLayer0ParameterIdentity() {
        Layer0Params params = new Layer0Params();
        assertEquals("Mainnet-L0", params.getId());
        assertEquals("pq-2026-10-L0", params.genesisTag());
        assertNotEquals(new Layer0TestParams().getId(), params.getId());
        assertNotEquals("Mainnet", params.getId(),
                "L0 must not share the base Mainnet parameter id");
    }

    @Test
    void productionHelperValuesMatchMainNetEpochLength() throws Exception {
        // Area H parity: operator scripts/docs must describe the consensus
        // slots-per-epoch of MainNetParams, not a stale 32-slot epoch.
        long slotsPerEpoch = new Layer0Params().getSlotsPerEpoch();
        Path root = null;
        for (Path p = Path.of("").toAbsolutePath(); p != null; p = p.getParent()) {
            if (Files.isRegularFile(p.resolve("helper/prod/validators/common.env"))) {
                root = p;
                break;
            }
        }
        Assumptions.assumeTrue(root != null, "helper/prod is not present in this build context");

        String commonEnv = Files.readString(root.resolve("helper/prod/validators/common.env"));
        assertFalse(commonEnv.contains("POS_SLOTS_PER_EPOCH=32"),
                "production helper epoch length must match MainNetParams");
        assertTrue(commonEnv.contains("POS_SLOTS_PER_EPOCH=" + slotsPerEpoch),
                "common.env must set POS_SLOTS_PER_EPOCH to the consensus value: " + slotsPerEpoch);

        String addnode = Files.readString(root.resolve("helper/prod/addnode.sh"));
        assertTrue(addnode.contains("POS_SLOTS_PER_EPOCH:-" + slotsPerEpoch),
                "addnode.sh sync threshold fallback must use the consensus epoch length");

        String prodMd = Files.readString(root.resolve("helper/prod/prod.md"));
        assertTrue(prodMd.contains("default " + slotsPerEpoch + " slots"),
                "prod.md must document the consensus epoch length");

        String migration = Files.readString(root.resolve("helper/prod/production-migration-plan.md"));
        assertTrue(migration.contains("12 s × " + slotsPerEpoch + " slots/epoch"),
                "migration plan must document the consensus epoch length");
    }
}
