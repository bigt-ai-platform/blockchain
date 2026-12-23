package net.bigtai.kafka;

import org.apache.kafka.streams.KafkaStreams;
import org.apache.kafka.streams.kstream.KStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import net.bigtai.core.AttestationData;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;
import net.bigtai.server.service.CasperService;

/**
 * Consumes validator attestations from Kafka and feeds them through the exact
 * same {@link CasperService#processVote} validation path as the HTTP endpoint.
 *
 * <p>Rationale: the gossip HTTP path for attestations proved lossy under load
 * (bursts + slow peers ⇒ dropped posts ⇒ no 2/3 quorum ⇒ global confirmation
 * stall). Kafka's durable ordered log guarantees every validator sees every
 * vote; per-validator slot ordering is preserved by keying on the validator
 * pubkey. Delivery is at-least-once — processVote is idempotent via its
 * latest-slot dedup.
 */
@Service
public class AttestationStreamHandler extends AbstractStreamHandler {

    private static final Logger log = LoggerFactory.getLogger(AttestationStreamHandler.class);

    @Autowired
    private CasperService casperService;

    @Autowired
    private net.bigtai.server.service.StoreService storeService;

    /**
     * H-d (latest review): at-least-once delivery means the same signed vote
     * arrives repeatedly. The key MUST include the signature: a copy with an
     * invalid signature is rejected by `processVote` by returning normally, so a
     * hash-only key would let an attacker suppress the real signed vote by
     * publishing the forged copy first. Bounded; a thrown transient failure
     * removes the key so a retry still works.
     */
    private static final java.util.Set<String> PROCESSED_VOTES =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Message hash + signature digest: two copies of one vote are one key; a
     * forged copy is not. The signature is hashed (not hex-encoded in full) and
     * rejected before key construction when oversized, so one padded Kafka
     * record cannot pin an unbounded key in this process-wide set.
     */
    static String voteKey(AttestationData att) {
        if (att == null || att.getMessageHash() == null || !att.withinByteBounds()) {
            return null;
        }
        byte[] sig = att.getSignature();
        String sigDigest = net.bigtai.core.Sha256Hash.of(sig == null ? new byte[0] : sig).toString();
        return att.getMessageHash().toString() + ":" + sigDigest;
    }

    @Override
    protected String topic() {
        return kafkaConfiguration.getAttestationTopic();
    }

    @Override
    protected void process(KStream<String, byte[]> stream) {
        stream.foreach((key, bytes) -> {
            if (foreignChainRecord(key)) return;
            if (!recordWithinBound(bytes)) {
                log.warn("Kafka attestation record dropped: payload out of bounds ({})",
                        bytes == null ? -1 : bytes.length);
                return;
            }
            BlockStoreInterface store = null;
            String voteKey = null;
            try {
                AttestationData att = Json.jsonmapper().readValue(bytes, AttestationData.class);
                voteKey = voteKey(att);
                if (voteKey != null) {
                    if (PROCESSED_VOTES.size() > 200_000) {
                        PROCESSED_VOTES.clear();
                    }
                    if (!PROCESSED_VOTES.add(voteKey)) {
                        return;
                    }
                }
                store = storeService.getStore();
                if (!casperService.processVote(att, store) && voteKey != null) {
                    // A locally lagging stake/justified view can reject a vote
                    // that becomes admissible later. Do not let that transient
                    // false verdict suppress a later re-delivery forever.
                    PROCESSED_VOTES.remove(voteKey);
                }
            } catch (Exception e) {
                if (voteKey != null) {
                    PROCESSED_VOTES.remove(voteKey); // retry transient failures
                }
                log.debug("attestation consume failed: {}", e.getMessage());
            } finally {
                if (store != null) {
                    try {
                        store.close();
                    } catch (Exception ignore) {
                    }
                }
            }
        });
    }

    /** The stream thread must not die when the broker is briefly unreachable: retry. */
}
