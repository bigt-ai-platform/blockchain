package net.bigtai.server.service;

import java.math.BigInteger;

import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;

/**
 * Chain-agnostic seam for bridge burn fee accounting. The bridge module
 * supplies the implementation so core consensus can subtract a bridge burn
 * from validator fee surplus and require an explicit fee without importing
 * bridge payload classes.
 */
public interface BridgeBurnFeePolicy {

    /**
     * The native BIG value destroyed by a bridge burn in {@code tx}, or zero
     * when the transaction is not a BIG burn. That amount is not fee revenue.
     */
    BigInteger burnedBigAmount(Transaction tx, NetworkParameters params);
}
