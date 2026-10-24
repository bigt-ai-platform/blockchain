package net.bigtangle.server.service;

import java.security.MessageDigest;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import net.bigtangle.store.BlockStoreInterface;

/** Proposer-election seed: the last finalized checkpoint hash, else a deterministic epoch seed. */
@Service
public class RandaoService {

    /** pos_state key holding the last FINALIZED checkpoint block hash (election seed). */
    public static final String FINALIZED_SELECTION_SEED_KEY = "fseed";

    /**
     * pos_state key holding the epoch of the checkpoint that produced
     * {@link #FINALIZED_SELECTION_SEED_KEY}. {@code 0} (or absent) means finality
     * has never advanced past the genesis checkpoint, so the seed is still
     * node-local rather than a chain fact.
     */
    public static final String FINALIZED_SELECTION_EPOCH_KEY = "fsep";

    @Autowired
    private net.bigtangle.params.NetworkParameters networkParameters;

    private long slotsPerEpoch() {
        return networkParameters != null ? networkParameters.getSlotsPerEpoch()
                : net.bigtangle.server.service.SlotService.SLOTS_PER_EPOCH_DEFAULT;
    }

    /**
     * The seed used to elect the proposer for {@code slot}: the last FINALIZED
     * checkpoint's block hash ({@code randao/fseed}). Finality is shared by every
     * node, so the elected proposer is a chain fact independent of a node's local
     * tip. Before any finality it falls back to the deterministic seed of the
     * epoch two back.
     */
    public static byte[] selectionMixForSlot(long slot, long slotsPerEpoch, BlockStoreInterface store) {
        if (store != null) {
            try {
                byte[] seed = store.getPosState("randao", FINALIZED_SELECTION_SEED_KEY);
                if (seed != null && seed.length > 0) {
                    return seed;
                }
            } catch (Exception e) {
                // fall through to the deterministic seed
            }
        }
        long sourceEpoch = slotsPerEpoch > 0 ? slot / slotsPerEpoch - 2 : -2;
        return sha256(String.valueOf(sourceEpoch).getBytes());
    }

    public byte[] getSelectionMix(long slot, BlockStoreInterface store) {
        return selectionMixForSlot(slot, slotsPerEpoch(), store);
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
