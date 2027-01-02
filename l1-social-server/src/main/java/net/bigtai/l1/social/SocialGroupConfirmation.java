package net.bigtai.l1.social;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.Block;
import net.bigtai.core.Transaction;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.server.service.base.handler.BlockConfirmationExtension;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * Applies the L1-SOCIAL group state machine from <b>confirmed blocks</b>.
 *
 * <p>Group records are ordinary UserData transactions ({@code dataclassname}
 * {@code SocialRecord}, payload {@code social.v1} JSON) inside a TRANSFER block,
 * so there is no dedicated block type to hang the state off. This extension is
 * registered in {@link net.bigtai.server.service.base.handler.BlockConfirmationExtensionRegistry}
 * and therefore sees every block the confirmation service confirms:</p>
 *
 * <ul>
 *   <li>{@link #checkPreConfirm} re-validates the block's {@code social.group*}
 *       records against the current projection. A rejection vetoes the block, so
 *       the rules are consensus-enforced on every node, not just at mempool
 *       admission (a peer cannot get an unauthorized kick into a block).</li>
 *   <li>{@link #confirmBlock} appends the block's ops to
 *       {@code social_group_ops} and advances the projection, idempotently per
 *       {@code (blockhash, txindex)}; on {@code confirmation=false} it unwinds
 *       the block's ops and rebuilds the projection from what is left.</li>
 * </ul>
 *
 * <p>The op log is snapshot-carried (Include), the projection is
 * Derived-recompute, so a node that joins from a reset snapshot reconstructs the
 * same group state as the nodes that were there from the start.</p>
 */
public class SocialGroupConfirmation implements BlockConfirmationExtension {

    private static final Logger log = LoggerFactory.getLogger(SocialGroupConfirmation.class);

    private final SocialGroupStore store;

    public SocialGroupConfirmation(SocialGroupStore store) {
        if (store == null) {
            throw new IllegalArgumentException("social group store is required");
        }
        this.store = store;
    }

    @Override
    public boolean checkPreConfirm(ServiceBaseConfirmation base, BlockWrap block, long chainlength,
            BlockStoreInterface blockStore) throws BlockStoreException {
        List<SocialGroupStore.Op> ops = groupOps(block.getBlock());
        if (ops.isEmpty()) {
            return true;
        }
        try {
            String err = store.validateBlock(ops);
            if (err != null) {
                log.warn("vetoing block {}: social group op rejected: {}", block.getBlockHash(), err);
                return false;
            }
            return true;
        } catch (Exception e) {
            throw new BlockStoreException(e);
        }
    }

    @Override
    public void confirmBlock(ServiceBaseConfirmation base, BlockWrap block, boolean confirmation,
            long chainlength, BlockStoreInterface blockStore) throws BlockStoreException {
        List<SocialGroupStore.Op> ops = groupOps(block.getBlock());
        if (ops.isEmpty()) {
            return;
        }
        byte[] blockhash = block.getBlockHash().getBytes();
        try {
            if (!confirmation) {
                store.unwindBlock(blockhash);
                return;
            }
            for (SocialGroupStore.Op op : ops) {
                String err = store.applyConfirmed(blockhash, op.txIndex(), chainlength, op.type(),
                        op.from(), op.to(), op.groupId(), op.policy());
                if (err != null) {
                    // The pre-confirm check already refused this; reaching here
                    // means the state moved underneath the block, so refuse it
                    // rather than diverge silently.
                    throw new BlockStoreException("social group op rejected at confirmation: "
                            + err);
                }
            }
        } catch (BlockStoreException e) {
            throw e;
        } catch (Exception e) {
            throw new BlockStoreException(e);
        }
    }

    /**
     * The block's {@code social.group*} records in transaction order. Malformed
     * or non-group records are skipped: every node skips them the same way, so
     * the outcome stays deterministic (and the record is still carried as
     * ordinary UserData).
     */
    static List<SocialGroupStore.Op> groupOps(Block block) {
        List<SocialGroupStore.Op> out = new ArrayList<>();
        if (block == null || block.getTransactions() == null) {
            return out;
        }
        List<Transaction> txs = block.getTransactions();
        for (int i = 0; i < txs.size(); i++) {
            Transaction tx = txs.get(i);
            if (tx == null || tx.getData() == null || !isSocialRecord(tx.getDataClassName())) {
                continue;
            }
            Map<?, ?> rec;
            try {
                rec = Json.jsonmapper().readValue(
                        new String(tx.getData(), StandardCharsets.UTF_8), Map.class);
            } catch (Exception e) {
                continue; // not a parsable record: no group state effect
            }
            if (rec == null) {
                continue;
            }
            Object type = rec.get("type");
            if (type == null || !String.valueOf(type).startsWith("social.group")) {
                continue; // follow/like/post records carry no group state
            }
            Object from = rec.get("from");
            if (from == null) {
                continue;
            }
            Object to = rec.get("to");
            Object groupId = rec.get("groupId");
            Object policy = rec.get("policy");
            out.add(new SocialGroupStore.Op(i, String.valueOf(type), String.valueOf(from),
                    to == null ? null : String.valueOf(to),
                    groupId == null ? null : String.valueOf(groupId),
                    policy == null ? null : String.valueOf(policy)));
        }
        return out;
    }

    private static boolean isSocialRecord(String dataClassName) {
        if (dataClassName == null) {
            return false;
        }
        return "SocialRecord".equals(dataClassName)
                || "social.v1".equals(dataClassName)
                || dataClassName.endsWith(".SocialRecord");
    }
}
