/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.response;

public class ErrorResponse extends AbstractResponse {

    /**
     * 2026-12-23 review item 13: a page is too dense for one response. The
     * sync client branches on this code, never on the message (the message
     * embeds the request URL).
     */
    public static final int DENSE_PAGE = 120;

    /**
     * Deterministic pruned-history error (R10/Phase 3a): the requested block,
     * range, output, receipt or state lies below the node's persisted floor or
     * its bytes were blanked. Never a silent empty result and distinct from a
     * normal 404.
     */
    public static final int PRUNED_HISTORY = 121;

    /**
     * The history read could not be answered right now because required local
     * state/floor metadata was unreadable or incomplete (R5 defer). Distinct
     * from both {@link #PRUNED_HISTORY} and a normal 404.
     */
    public static final int HISTORY_DEFERRED = 122;

    public static AbstractResponse create(int error) {
        ErrorResponse res = new ErrorResponse();
        res.setErrorcode(error);
        return res;
    }

}
