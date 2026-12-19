package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.PQKey;
import net.bigtai.core.StakeBond;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;

/**
 * H3 (2026-12-01 review): reverting the inactivity leak must restore the EXACT
 * pre-leak bond state — the original bond outpoints/amounts, their UTXOs
 * (unspent), the aggregate stake and the bond identity — and it must be
 * idempotent. A crash between the burn and the replacement mint must not
 * double-burn or double-mint on retry.
 */
class LeakRevertRestoresBondTest {

    private LeakBondFixture fixture;
    private CasperService casper;
    private PQKey validator;
    private StakeBond original;
    private final BigInteger bond = BigInteger.valueOf(1_000_000);

    @BeforeEach
    void setUp() throws Exception {
        fixture = new LeakBondFixture();
        validator = PQKey.createNew();
        fixture.buildChain(null, List.of(validator));
        fixture.deposit(validator, bond);
        original = fixture.bondedOutput(validator.getPubKey(), bond);
        casper = LeakBondFixture.casper(fixture.params);
    }

    @Test
    void unconfirmingTheBoundaryRestoresTheOriginalBondAndStake() throws Exception {
        casper.applyInactivityLeak(LeakBondFixture.LEAK_EPOCH, fixture.boundary, fixture.proxy());
        BigInteger leaked = fixture.amount(validator.getPubKey());
        assertTrue(leaked.compareTo(bond) < 0, "the leak reduces the recorded weight");
        StakeBond replacement = fixture.bondsOf(validator.getPubKey()).get(0);
        assertFalse(replacement.getBlockHash().equals(original.getBlockHash()),
                "the pre-leak bond row was replaced");
        StakeBond durableOriginal = fixture.bondsIncludingBurnedOf(validator.getPubKey()).stream()
                .filter(b -> b.getBlockHash().equals(original.getBlockHash())
                        && b.getTxHash().equals(original.getTxHash()))
                .findFirst().orElse(null);
        assertNotNull(durableOriginal, "C2: the original row is marked burned, not deleted");
        assertTrue(durableOriginal.getBurnedAt() >= 0);
        assertEquals(fixture.boundary.getHash(), durableOriginal.getBurnedBy(),
                "C2: the leak boundary identifies the branch that burned it");

        casper.revertInactivityLeak(fixture.boundary, fixture.proxy());

        assertEquals(bond, fixture.amount(validator.getPubKey()),
                "revert restores the exact pre-leak stake amount");
        List<StakeBond> bonds = fixture.bondsOf(validator.getPubKey());
        assertEquals(1, bonds.size());
        assertEquals(original.getBlockHash(), bonds.get(0).getBlockHash());
        assertEquals(original.getTxHash(), bonds.get(0).getTxHash());
        assertEquals(original.getOutputIndex(), bonds.get(0).getOutputIndex());
        assertEquals(original.getAmount(), bonds.get(0).getAmount());

        UTXO restored = fixture.output(original.getBlockHash(), original.getTxHash(),
                original.getOutputIndex());
        assertNotNull(restored);
        assertFalse(restored.isSpent(), "the original bond UTXO is unspent again");
        assertNull(restored.getSpenderBlockHash());

        UTXO mint = fixture.output(replacement.getBlockHash(), replacement.getTxHash(),
                replacement.getOutputIndex());
        assertNotNull(mint);
        assertTrue(fixture.isBurned(mint), "the replacement mint is cancelled by the revert");
        assertNull(fixture.pos.get(CasperService.LEAK_SERVICE + "/applied_epoch_"
                + LeakBondFixture.LEAK_EPOCH));
        assertNull(fixture.pos.get(CasperService.LEAK_SERVICE + "/"
                + CasperService.leakBasisKey(LeakBondFixture.LEAK_EPOCH, fixture.boundary)));
    }

    @Test
    void aSecondRevertIsANoOp() throws Exception {
        casper.applyInactivityLeak(LeakBondFixture.LEAK_EPOCH, fixture.boundary, fixture.proxy());
        casper.revertInactivityLeak(fixture.boundary, fixture.proxy());
        BigInteger afterFirst = fixture.amount(validator.getPubKey());
        int bondsAfterFirst = fixture.bondsOf(validator.getPubKey()).size();

        casper.revertInactivityLeak(fixture.boundary, fixture.proxy());

        assertEquals(afterFirst, fixture.amount(validator.getPubKey()),
                "a second revert must not credit the weight again");
        assertEquals(bondsAfterFirst, fixture.bondsOf(validator.getPubKey()).size());
        assertFalse(fixture.output(original.getBlockHash(), original.getTxHash(),
                original.getOutputIndex()).isSpent());
    }

    @Test
    void aCrashBetweenBurnAndMintRetriesWithoutDoubleApplying() throws Exception {
        fixture.failNextMint = true;
        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> casper.applyInactivityLeak(LeakBondFixture.LEAK_EPOCH, fixture.boundary,
                        fixture.proxy()),
                "H2: a mid-apply store failure aborts the batch");

        // The intent record exists, the full-value bond is burned, but the
        // replacement was never minted and the epoch is not marked applied.
        assertTrue(fixture.isBurned(fixture.output(original.getBlockHash(), original.getTxHash(),
                original.getOutputIndex())), "the burn landed before the crash");
        assertNull(fixture.pos.get(CasperService.LEAK_SERVICE + "/applied_epoch_"
                + LeakBondFixture.LEAK_EPOCH));

        casper.applyInactivityLeak(LeakBondFixture.LEAK_EPOCH, fixture.boundary, fixture.proxy());

        assertNotNull(fixture.pos.get(CasperService.LEAK_SERVICE + "/applied_epoch_"
                + LeakBondFixture.LEAK_EPOCH), "the retry completes the epoch");
        BigInteger leaked = fixture.amount(validator.getPubKey());
        assertEquals(leaked, fixture.bondTotal(validator.getPubKey()),
                "the retry mints the reduced value exactly once");
        assertEquals(1, fixture.bondsOf(validator.getPubKey()).size(),
                "the retry does not leave the burned row behind or mint twice");
        assertEquals(2, fixture.mintAttempts,
                "the mint was attempted twice (the failed one and the completed one)");
        assertEquals(1, fixture.outputs.values().stream().filter(fixture::isBurned).count(),
                "exactly one output is burned, whatever the retry count");

        casper.revertInactivityLeak(fixture.boundary, fixture.proxy());
        assertEquals(bond, fixture.amount(validator.getPubKey()),
                "the revert still restores the exact pre-leak amount after a crashed apply");
        assertEquals(original.getBlockHash(), fixture.bondsOf(validator.getPubKey()).get(0).getBlockHash());
        assertFalse(fixture.output(original.getBlockHash(), original.getTxHash(),
                original.getOutputIndex()).isSpent());
    }

    @Test
    void aTopUpAndSlashBetweenApplyAndRevertSurviveTheValueRealRevert() throws Exception {
        casper.applyInactivityLeak(LeakBondFixture.LEAK_EPOCH, fixture.boundary, fixture.proxy());
        BigInteger leaked = fixture.amount(validator.getPubKey());

        // A later top-up (a new bonded output) and a later slash both land on
        // top of the leaked row.
        BigInteger topUp = BigInteger.valueOf(5_000);
        StakeBond added = fixture.bondedOutput(validator.getPubKey(), topUp);
        fixture.deposits.get(Utils.HEX.encode(validator.getPubKey()))
                .setAmount(leaked.add(topUp));
        BigInteger slash = BigInteger.valueOf(1_000);
        fixture.deposits.get(Utils.HEX.encode(validator.getPubKey()))
                .setAmount(fixture.amount(validator.getPubKey()).subtract(slash));

        casper.revertInactivityLeak(fixture.boundary, fixture.proxy());

        assertEquals(bond.add(topUp).subtract(slash), fixture.amount(validator.getPubKey()),
                "revert adds the exact leak delta back; the top-up and slash stay applied");
        assertTrue(fixture.bondsOf(validator.getPubKey()).stream()
                .anyMatch(b -> b.getBlockHash().equals(added.getBlockHash())
                        && b.getAmount().equals(topUp)),
                "the later top-up bond must survive the revert");
    }

    @Test
    void aCrashAfterTheRevertDeletesTheReplacementBondRetriesToCompletion() throws Exception {
        casper.applyInactivityLeak(LeakBondFixture.LEAK_EPOCH, fixture.boundary, fixture.proxy());
        assertTrue(fixture.isBurned(fixture.output(original.getBlockHash(), original.getTxHash(),
                original.getOutputIndex())),
                "precondition: the leak burned the original bond");

        fixture.failAfterBondDelete = true;
        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> casper.revertInactivityLeak(fixture.boundary, fixture.proxy()),
                "a failure after deleting the replacement bond aborts the unwind");
        assertTrue(fixture.bondsOf(validator.getPubKey()).isEmpty(),
                "precondition: the replacement bond row is already gone");

        // A retry must recognize its own partially completed revert; the
        // missing replacement row must not look like a newer leak superseding
        // this mint (which used to defer forever).
        casper.revertInactivityLeak(fixture.boundary, fixture.proxy());

        assertEquals(bond, fixture.amount(validator.getPubKey()),
                "the retried revert restores the exact pre-leak stake amount");
        assertEquals(1, fixture.bondsOf(validator.getPubKey()).size());
        assertEquals(original.getBlockHash(), fixture.bondsOf(validator.getPubKey()).get(0).getBlockHash());
        assertFalse(fixture.output(original.getBlockHash(), original.getTxHash(),
                original.getOutputIndex()).isSpent(),
                "the original bond output is unspent again");
        assertNull(fixture.pos.get(CasperService.LEAK_SERVICE + "/delta_"
                + LeakBondFixture.LEAK_EPOCH + "_" + Utils.HEX.encode(validator.getPubKey())));
    }

}
