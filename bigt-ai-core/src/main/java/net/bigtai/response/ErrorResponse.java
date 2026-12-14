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

    public static AbstractResponse create(int error) {
        ErrorResponse res = new ErrorResponse();
        res.setErrorcode(error);
        return res;
    }

}
