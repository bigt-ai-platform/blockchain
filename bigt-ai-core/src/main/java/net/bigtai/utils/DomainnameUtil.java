/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *******************************************************************************/
package net.bigtai.utils;

import net.bigtai.core.Utils;

public class DomainnameUtil {

    public static String matchParentDomainname(String domainname) {
        if (Utils.isBlank(domainname)) {
            return "";
        }
        if (domainname.indexOf(".") < 0) {
            return "";
        }
        String str = domainname.substring(domainname.indexOf(".") + 1);
        return str;
    }
}
