/*******************************************************************************
 *  Copyright   2018  Inasset GmbH.
 *
 *******************************************************************************/
package net.bigtai.exception;

/**
 * 2026-12-23 review item 13: a typed server error carrying the response's
 * {@code errorcode}. Callers must branch on the code, never on the message:
 * {@link net.bigtai.utils.OkHttp3Util} embeds the request URL in the message,
 * so text matching classified every error from the chain-length endpoint as a
 * dense page.
 */
public class ServerErrorException extends RuntimeException {

    private final int code;

    public ServerErrorException(int code, String url, String message) {
        super("Server:" + url + " Server Error: " + (message == null ? code : message));
        this.code = code;
    }

    public int getCode() {
        return code;
    }
}
