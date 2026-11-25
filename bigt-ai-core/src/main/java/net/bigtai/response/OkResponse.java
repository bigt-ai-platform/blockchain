/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.response;

public class OkResponse extends AbstractResponse {

    public static AbstractResponse create() {
        OkResponse res = new OkResponse();
        res.setErrorcode(0);
        return res;
    }
}
