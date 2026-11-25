package net.bigtai.server;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import net.bigtai.response.ServerinfoResponse;
import net.bigtai.server.service.RequesterSeedDiscovery;

/**
 * Registry-compatible {@code /serverinfolist}: this node and the peers it
 * verified recently, so any node can act as a discovery seed.
 */
@RestController
public class ServerInfoController {

    @Autowired
    private RequesterSeedDiscovery requesterSeedDiscovery;

    @PostMapping("/serverinfolist")
    public ServerinfoResponse serverInfoList() {
        return ServerinfoResponse.create(requesterSeedDiscovery.verifiedPeers());
    }
}
