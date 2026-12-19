package net.bigtai.server.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.StringTokenizer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import jakarta.servlet.http.HttpServletRequest;
import net.bigtai.core.UserData;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.UserDataResponse;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.ApiCall;
import net.bigtai.store.BlockStoreInterface;

@Service
public class UserDataService {

    private static final Logger logger = LoggerFactory.getLogger(UserDataService.class);
    @Autowired
    ServerConfiguration serverConfiguration;

    public byte[] getUserData(String dataclassname, String pubKey, BlockStoreInterface store) throws BlockStoreException {
        UserData userData = store.queryUserDataWithPubKeyAndDataclassname(dataclassname, pubKey);
        if (userData != null) {
            return userData.getData();
        }
        return new byte[0];
    }

    public AbstractResponse getUserDataList(int blocktype, List<String> pubKeyList, BlockStoreInterface store)
            throws BlockStoreException {
        List<UserData> userDatas = store.getUserDataListWithBlocktypePubKeyList(blocktype, pubKeyList);
        List<String> dataList = new ArrayList<>();
        for (UserData userData : userDatas) {
            if (userData.getData() == null) {
                continue;
            }
            dataList.add(Utils.HEX.encode(userData.getData()));
        }
        return UserDataResponse.createUserDataResponse(dataList);
    }

    public boolean ipCheck(String reqCmd, byte[] contentBytes,
                           HttpServletRequest httprequest) {
        if (!serverConfiguration.getIpcheck())
            return true;

        String remoteAddr = remoteAddr(httprequest);
        if (serverConfiguration.getAllowIPlist().contains(remoteAddr)
                || "127.0.0.1".equals(remoteAddr)
                || "172.18.0.1".equals(remoteAddr)) {
            return true;
        }
        if (serverConfiguration.getDeniedIPlist().contains(remoteAddr)) {
            // logger.debug(serverConfiguration.getDeniedIPlist().toString());
            return false;
        }
        if (denieds.contains(remoteAddr)) {
            logger.debug("denied {}  size denieds={}", remoteAddr, denieds.size());
            return false;
        }
        return true;

    }

    public synchronized void addStatistcs(String reqCmd, String remoteAddr) {
        // 2026-12-22 review item 13c: bound the map, the per-address list and
        // the stored command string; the old HashMap was unbounded and
        // unsynchronised.
        List<ApiCall> l = staticsticCalls.get(remoteAddr);
        if (l == null) {
            if (staticsticCalls.size() >= 10_000) {
                staticsticCalls.clear();
            }
            l = new ArrayList<>();
            staticsticCalls.put(remoteAddr, l);
        }
        if (l.size() < 256) {
            String cmd = reqCmd == null ? "" : (reqCmd.length() > 128 ? reqCmd.substring(0, 128) : reqCmd);
            l.add(new ApiCall(remoteAddr, cmd, System.currentTimeMillis()));
        }
    }

    Map<String, List<ApiCall>> staticsticCalls = new HashMap<>();
    Set<String> denieds = new HashSet<>();
    Long updatetime = 0L;
    Long updatetimeStat = 0L;

    // last 15 seconds schedule interval
    // call api 15 times per seconds, as attack
    public synchronized void calcDenied() {
        // if(! serverConfiguration.getIpcheck()) return ;
        try {
            logger.debug("calcDenied staticsticCalls size =  {}", staticsticCalls.size());
            for (Entry<String, List<ApiCall>> a : staticsticCalls.entrySet()) {

                List<ApiCall> s = a.getValue().stream().filter(
                        c -> c != null && c.getTime() != null && c.getTime() > (System.currentTimeMillis() - 15000))
                        .toList();
                logger.debug("a.getKey() calls =  {} -> {}", a.getKey(), s.size());
                for (ApiCall l : s) {
                    logger.debug(" a.getKey() calls  {}  detail {}", a.getKey(), l.toString());
                }
                if (s.size() > 9) {
                    logger.debug("add to may be denied = {}", a.getKey());

                    denieds.add(a.getKey());
                }
            }
        } catch (Exception e) {
            logger.debug("", e);
        }
        if (updatetimeStat < System.currentTimeMillis() - 60 * 1000) {
            logger.debug("staticsticCalls reset  ");
            staticsticCalls = new HashMap<>();
            updatetimeStat = System.currentTimeMillis();
        }
        if (updatetime < System.currentTimeMillis() - 2 * 60 * 60 * 1000) {
            logger.debug("reset denied  ");
            denieds = new HashSet<>();
            updatetime = System.currentTimeMillis();
        }
    }

    /**
     * 2026-12-22 review item 24: {@code X-Forwarded-For} was trusted from every
     * caller. A remote client could claim {@code 127.0.0.1} to bypass the IP
     * checks or claim a validator's address to get that validator rate-banned.
     * Only a direct peer that is itself a trusted proxy may supply the header.
     */
    public static boolean isTrustedProxyPeer(String directRemote, ServerConfiguration configuration) {
        if (directRemote == null || directRemote.isEmpty()) {
            return false;
        }
        if ("127.0.0.1".equals(directRemote)
                || "0:0:0:0:0:0:0:1".equals(directRemote)
                || "::1".equals(directRemote)
                || "172.18.0.1".equals(directRemote)) {
            return true;
        }
        if (configuration == null || configuration.getAllowIPlist() == null) {
            return false;
        }
        return configuration.getAllowIPlist().contains(directRemote);
    }

    /** Resolve the client address, honoring X-Forwarded-For only from a trusted proxy peer. */
    public static String resolveRemoteAddr(HttpServletRequest request, ServerConfiguration configuration) {
        if (request == null) {
            return null;
        }
        String direct = request.getRemoteAddr();
        String forwarded = request.getHeader("X-FORWARDED-FOR");
        if (forwarded == null || forwarded.isBlank()
                || !isTrustedProxyPeer(direct, configuration)) {
            return direct;
        }
        // 2026-12-19 review: proxies APPEND the peer address, so only the
        // rightmost untrusted hop is trustworthy. The leftmost entry is
        // client-controlled: a remote client can send
        // "X-Forwarded-For: 127.0.0.1" and a trusted proxy turns it into
        // "127.0.0.1, real-client". Walk right-to-left past hops that are
        // themselves trusted proxies; the first untrusted hop is the client.
        String[] hops = forwarded.split(",");
        String leftmost = null;
        for (int i = hops.length - 1; i >= 0; i--) {
            String hop = hops[i].trim();
            if (hop.isEmpty()) {
                continue;
            }
            leftmost = hop;
            if (!isTrustedProxyPeer(hop, configuration)) {
                return hop;
            }
        }
        // Every hop is a trusted proxy (or the header had no values): keep the
        // chain's origin entry rather than trusting a different position.
        return leftmost != null ? leftmost : direct;
    }

    public String remoteAddr(HttpServletRequest request) {
        return resolveRemoteAddr(request, serverConfiguration);
    }

}
