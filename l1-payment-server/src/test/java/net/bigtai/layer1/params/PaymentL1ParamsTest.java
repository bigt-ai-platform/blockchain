package net.bigtai.layer1.params;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;

/** The payment chain's parameter identity must include its chain id. */
class PaymentL1ParamsTest {

    @Test
    void chainIdParticipatesInParameterIdentity() {
        PaymentL1Params a = new PaymentL1Params();
        PaymentL1Params b = new PaymentL1Params("PAYMENT-B");
        assertEquals("Mainnet-PAYMENT", a.getId());
        assertEquals("Mainnet-PAYMENT-B", b.getId());
        assertNotEquals(a, b);
        assertNotEquals(a.hashCode(), b.hashCode());
        assertNotEquals(a.genesisTag(), b.genesisTag());

        PaymentL1TestParams ta = new PaymentL1TestParams();
        PaymentL1TestParams tb = new PaymentL1TestParams("PAYMENT-B");
        assertEquals("Test-PAYMENT", ta.getId());
        assertEquals("Test-PAYMENT-B", tb.getId());
        assertNotEquals(ta, tb);
    }
}
