package net.bigtai.core;

/**
 * VAL-4 (review 2026-12-05): the validator-key index could not complete its
 * store-backed lookup. This is missing state, not "the key does not exist", so
 * callers must defer: the attester may be a genuine member of a branch this node
 * has not applied yet, and a transient store error must not become a verdict.
 */
public class PubkeyLookupException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public PubkeyLookupException(String message, Throwable cause) {
        super(message, cause);
    }
}
