package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.params.TestParams;

class PenaltySinkTest {

    @Test
    void reserveAddressAndScriptAreDeterministicAndChainDerived() throws Exception {
        TestParams params = TestParams.get();
        assertArrayEquals(PenaltySink.addressHash(params), PenaltySink.addressHash(TestParams.get()),
                "the reserve derivation must be deterministic");
        assertEquals(PenaltySink.addressBase58(params), PenaltySink.address(params).toBase58());
        assertNotNull(PenaltySink.script(params));
        assertEquals(25, PenaltySink.script(params).getProgram().length,
                "the reserve is a standard P2PKH output");
        Address parsed = Address.fromBase58(params, PenaltySink.addressBase58(params));
        assertEquals(PenaltySink.address(params), parsed);
    }
}
