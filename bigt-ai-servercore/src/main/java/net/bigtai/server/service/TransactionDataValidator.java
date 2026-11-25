package net.bigtai.server.service;

import net.bigtai.core.Transaction;
import net.bigtai.exception.VerificationException;

/** Module hook for mempool validation of a typed transaction payload. */
public interface TransactionDataValidator {

    boolean supports(String dataClassName);

    void validate(Transaction tx) throws VerificationException;
}
