package net.bigtangle.layer0.params;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtangle.core.SlotDataCodec;

public class Layer0ParamsTest {

    @Test
    public void historicalJsonBeaconsRemainValidBelowTheCompatibilityFloor() {
        Layer0Params params = new Layer0Params();
        assertEquals(180_000L, params.legacySlotDataAcceptedBelowHeight());
        assertEquals(SlotDataCodec.CLASS_COMPACT, SlotDataCodec.classFor(params, 160_343));
        assertTrue(SlotDataCodec.acceptsClass(SlotDataCodec.CLASS_JSON, params, 160_343));
        assertTrue(SlotDataCodec.acceptsClass(SlotDataCodec.CLASS_COMPACT, params, 160_343));
        assertFalse(SlotDataCodec.acceptsClass(SlotDataCodec.CLASS_JSON, params, 180_000));
        assertTrue(SlotDataCodec.acceptsClass(SlotDataCodec.CLASS_COMPACT, params, 180_000));
    }
}
