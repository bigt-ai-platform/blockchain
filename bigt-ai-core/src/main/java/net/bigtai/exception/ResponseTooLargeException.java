/*******************************************************************************
 *  Copyright   2018  Inasset GmbH.
 *
 *******************************************************************************/
package net.bigtai.exception;

import java.io.IOException;

/**
 * The LOCAL HTTP client's response-size cap was exceeded (see
 * {@link net.bigtai.utils.OkHttp3Util}). This is the only page-size signal:
 * a peer error envelope whose message happens to contain similar text is a
 * peer failure, not a local cap.
 */
public class ResponseTooLargeException extends IOException {

    private static final long serialVersionUID = 1L;

    public ResponseTooLargeException(String message) {
        super(message);
    }
}
