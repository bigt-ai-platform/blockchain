/*******************************************************************************
 *  Copyright   2018  Inasset GmbH.
 *
 *******************************************************************************/
package net.bigtai.exception;

/**
 * 2026-12-23 review item 13: a page request that is too wide or too large for
 * one response. It is a "use a smaller page" signal, not a peer fault, so the
 * client halves the page instead of quarantining an honest peer.
 */
public class DensePageException extends BlockStoreException {

    public DensePageException(String message) {
        super(message);
    }

    public DensePageException(String message, Throwable cause) {
        super(message, cause);
    }
}
