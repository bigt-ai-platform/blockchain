package net.bigtangle.server.service;

import net.bigtangle.core.Transaction;
import net.bigtangle.exception.VerificationException;

/** Module hook for mempool validation of a typed transaction payload. */
public interface TransactionDataValidator {

    boolean supports(String dataClassName);

    void validate(Transaction tx) throws VerificationException;
}
