package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.PQKey;
import net.bigtai.core.StakeBond;
import net.bigtai.core.UTXO;

/**
 * H3 (2026-12-01 review): the inactivity leak must be VALUE-REAL. A leaked
 * validator's bonded value has to shrink by the same amount as its recorded
 * stake weight, so the exit pays the reduced value; an un-leaked validator is
 * untouched and no value is created.
 *
 * <p>Red before the fix: {@code applyInactivityLeak} only rewrote
 * {@code stake_deposits.amount}, so the bond set, the bonded UTXO and the exit
 * value stayed at the pre-leak amount.
 */
class ValueRealLeakExitTest {

    private LeakBondFixture fixture;
    private CasperService casper;
    private PQKey leaked;
    private PQKey online;
    private StakeBond leakedBond;
    private StakeBond onlineBond;
    private final BigInteger bond = BigInteger.valueOf(1_000_000);

    @BeforeEach
    void setUp() throws Exception {
        fixture = new LeakBondFixture();
        leaked = PQKey.createNew();
        online = PQKey.createNew();
        fixture.buildChain(online, List.of(leaked, online));
        fixture.deposit(leaked, bond);
        fixture.deposit(online, bond);
        leakedBond = fixture.bondedOutput(leaked.getPubKey(), bond);
        onlineBond = fixture.bondedOutput(online.getPubKey(), bond);
        casper = LeakBondFixture.casper(fixture.params);
    }

    @Test
    void aLeakedValidatorCanOnlyWithdrawTheReducedBondedValue() throws Exception {
        casper.applyInactivityLeak(LeakBondFixture.LEAK_EPOCH, fixture.boundary, fixture.proxy());

        BigInteger weight = fixture.amount(leaked.getPubKey());
        assertTrue(weight.compareTo(bond) < 0, "the leak must reduce the recorded stake weight");
        assertEquals(weight, fixture.bondTotal(leaked.getPubKey()),
                "the bonded value must equal the recorded stake weight at exit");

        List<StakeBond> bonds = fixture.bondsOf(leaked.getPubKey());
        assertEquals(1, bonds.size(), "the bond set is replaced by one reduced output");
        StakeBond replacement = bonds.get(0);
        assertEquals(weight, replacement.getAmount());
        assertEquals(fixture.boundary.getHash(), replacement.getBlockHash(),
                "the replacement bond lives at the leak boundary, a real (confirmed) block");

        UTXO minted = fixture.output(replacement.getBlockHash(), replacement.getTxHash(),
                replacement.getOutputIndex());
        assertNotNull(minted, "the reduced bonded value must exist as a real UTXO");
        assertEquals(weight, minted.getValue().getValue(),
                "the exit UTXO must carry exactly the reduced value");
        assertFalse(minted.isSpent(), "the replacement bond is live (withdrawable at exit)");

        BigInteger leaked = bond.subtract(weight);
        UTXO sink = fixture.output(replacement.getBlockHash(), replacement.getTxHash(),
                CasperService.LEAK_SINK_OUTPUT_INDEX);
        assertNotNull(sink, "the leaked value must be transferred to the protocol reserve");
        assertEquals(leaked, sink.getValue().getValue(),
                "the reserve carries exactly the leaked value");
        assertEquals(PenaltySink.addressBase58(fixture.params), sink.getAddress(),
                "the sink is the deterministic protocol reserve address");
        assertFalse(fixture.isBurned(sink), "the reserve output is not burned");

        // The original full-value bond is burned: value can only be withdrawn once.
        UTXO burned = fixture.output(leakedBond.getBlockHash(), leakedBond.getTxHash(),
                leakedBond.getOutputIndex());
        assertNotNull(burned);
        assertTrue(fixture.isBurned(burned),
                "the pre-leak bond outpoint must be burned with the ZERO_HASH marker");
    }

    @Test
    void anUnLeakedValidatorIsUnchanged() throws Exception {
        BigInteger onlineWeight = fixture.amount(online.getPubKey());

        casper.applyInactivityLeak(LeakBondFixture.LEAK_EPOCH, fixture.boundary, fixture.proxy());

        assertEquals(onlineWeight, fixture.amount(online.getPubKey()),
                "a validator that attested the epoch pays no leak");
        List<StakeBond> bonds = fixture.bondsOf(online.getPubKey());
        assertEquals(1, bonds.size());
        assertEquals(onlineBond.getBlockHash(), bonds.get(0).getBlockHash());
        assertEquals(onlineBond.getAmount(), bonds.get(0).getAmount());
        UTXO output = fixture.output(onlineBond.getBlockHash(), onlineBond.getTxHash(),
                onlineBond.getOutputIndex());
        assertFalse(output.isSpent(), "the un-leaked validator's bond stays live");
        assertFalse(fixture.isBurned(output));
    }

    @Test
    void theValueBurnedMinusTheValueMintedEqualsTheWeightRemoved() throws Exception {
        BigInteger leakedBefore = fixture.amount(leaked.getPubKey());
        BigInteger onlineBefore = fixture.amount(online.getPubKey());

        casper.applyInactivityLeak(LeakBondFixture.LEAK_EPOCH, fixture.boundary, fixture.proxy());

        UTXO burnedOutput = fixture.output(leakedBond.getBlockHash(), leakedBond.getTxHash(),
                leakedBond.getOutputIndex());
        assertNotNull(burnedOutput);
        assertTrue(fixture.isBurned(burnedOutput));
        BigInteger burned = burnedOutput.getValue().getValue();

        StakeBond replacement = fixture.bondsOf(leaked.getPubKey()).get(0);
        UTXO minted = fixture.output(replacement.getBlockHash(), replacement.getTxHash(),
                replacement.getOutputIndex());
        assertNotNull(minted);
        BigInteger mintedValue = minted.getValue().getValue();
        UTXO sink = fixture.output(replacement.getBlockHash(), replacement.getTxHash(),
                CasperService.LEAK_SINK_OUTPUT_INDEX);
        assertNotNull(sink, "the leaked value must be minted to the protocol reserve");
        BigInteger sinkValue = sink.getValue().getValue();
        BigInteger weightRemoved = leakedBefore.subtract(fixture.amount(leaked.getPubKey()));

        assertEquals(leakedBond.getAmount(), burned, "every bonded output of the validator is burned");
        assertEquals(weightRemoved, sinkValue,
                "the reserve receives exactly the weight removed");
        assertEquals(0, burned.subtract(mintedValue.add(sinkValue)).compareTo(BigInteger.ZERO),
                "burned value must equal replacement plus reserve (100B supply unchanged)");
        assertTrue(mintedValue.signum() >= 0);
        assertEquals(onlineBefore, fixture.amount(online.getPubKey()),
                "the un-leaked validator contributes nothing to the burn/mint");
    }
}
