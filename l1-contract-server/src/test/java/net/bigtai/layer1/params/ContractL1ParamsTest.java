package net.bigtai.layer1.params;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * The contract chain is NOT part of the fresh L0/ORDER reset, but
 * {@code ContractL1ServerStart} scans {@code l1.contract.confirmation} and
 * therefore loads {@code L1ContractExecutionConfirmation}. That class must keep
 * the {@code isHardeningActive} parameter gate: folding it to "always on" would
 * switch on prediction rollback compensation (unconfirming every
 * {@code CONTRACT_EVENT}/{@code CANCEL} a beacon references) on the contract
 * chain as well.
 *
 * <p>This test pins the reason. If {@code ContractL1Params} ever starts
 * activating a hardening height, that assumption has changed and the gate in
 * {@code L1ContractExecutionConfirmation} must be revisited.
 */
class ContractL1ParamsTest {

    @Test
    void theContractChainDoesNotActivateTheOrderHardeningRules() {
        ContractL1Params params = new ContractL1Params();
        assertFalse(params.isHardeningActive(0L), "genesis must not be hardened on the contract chain");
        assertFalse(params.isHardeningActive(1_000_000L),
                "the contract chain keeps the historical MAX activation height");
    }

    @Test
    void chainIdParticipatesInContractParameterIdentity() {
        ContractL1Params a = new ContractL1Params();
        ContractL1Params b = new ContractL1Params("L1-contract-b");
        assertEquals("Mainnet-L1-contract", a.getId());
        assertEquals("Mainnet-L1-contract-b", b.getId());
        assertNotEquals(a, b);
        assertNotEquals(a.hashCode(), b.hashCode());
        assertNotEquals(a.genesisTag(), b.genesisTag());
    }
}
