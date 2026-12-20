package net.bigtai.server.service;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.store.BlockStoreInterface;

/** Shared test helpers for branch facts and branch-derived lifecycle tests. */
public final class BranchFactTestSupport {

    private BranchFactTestSupport() {
    }


    /**
     * Materialize the branch reference summary a confirmed beacon carries in
     * production, accepting every declared reference. Fixtures that manually
     * put a beacon should call this so strict missing-summary readers see the
     * explicit branch position rather than deferring.
     */
    public static void materializeSummary(Block beacon, BlockStoreInterface store) {
        if (beacon == null || store == null || beacon.getBlockType() != BlockType.BLOCKTYPE_BEACON
                || beacon.getTransactions() == null || beacon.getTransactions().isEmpty()
                || beacon.getTransactions().get(0).getData() == null) {
            return;
        }
        try {
            RewardInfo ri = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
            Set<Sha256Hash> refs = new HashSet<>();
            if (ri != null && ri.getBlocks() != null) {
                for (Sha256Hash h : ri.getBlocks()) {
                    if (h != null) {
                        refs.add(h);
                    }
                }
            }
            StringBuilder sb = new StringBuilder("B|1\n");
            refs.stream().sorted().forEach(h -> sb.append("A|").append(h).append('\n'));
            store.savePosState(net.bigtai.server.service.base.ReferenceVerdicts.OUTCOME_SERVICE,
                    "sum|" + Utils.HEX.encode(beacon.getHash().getBytes()),
                    net.bigtai.server.service.base.ReferenceVerdicts.frameSummary(sb.toString()));
        } catch (Exception ignore) {
            // Best-effort fixture helper.
        }
    }

    public static void recordConfirmed(Block beacon, Collection<Block> accepted, BlockStoreInterface store) {
        BranchFacts.record(beacon, accepted, store);
        // Materialize the explicit branch reference summary the production
        // confirmation path writes for every confirmed beacon. Missing-summary
        // readers now defer rather than treating absence as "all accepted".
        try {
            Set<Sha256Hash> acceptedHashes = new HashSet<>();
            if (accepted != null) {
                for (Block b : accepted) {
                    if (b != null && b.getHash() != null) {
                        acceptedHashes.add(b.getHash());
                    }
                }
            }
            Set<Sha256Hash> losing = new HashSet<>();
            if (beacon != null && beacon.getTransactions() != null && !beacon.getTransactions().isEmpty()) {
                RewardInfo ri = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
                if (ri != null && ri.getBlocks() != null) {
                    for (Sha256Hash h : ri.getBlocks()) {
                        if (h != null && !acceptedHashes.contains(h)) {
                            losing.add(h);
                        }
                    }
                }
            }
            StringBuilder sb = new StringBuilder("B|1\n");
            acceptedHashes.stream().sorted().forEach(h -> sb.append("A|").append(h).append('\n'));
            losing.stream().sorted().forEach(h -> sb.append("L|").append(h).append('\n'));
            store.savePosState(net.bigtai.server.service.base.ReferenceVerdicts.OUTCOME_SERVICE,
                    "sum|" + Utils.HEX.encode(beacon.getHash().getBytes()),
                    net.bigtai.server.service.base.ReferenceVerdicts.frameSummary(sb.toString()));
        } catch (Exception ignore) {
            // minimal fixture stores without pos_state keep legacy fixture shape
        }
    }

    public static Block stakeBlock(NetworkParameters params, Block parent, PQKey depositor, BigInteger amount,
            long height) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_STAKE);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            byte[] pubkey = depositor.getPubKey();
            out.writeInt(pubkey.length);
            out.write(pubkey);
            byte[] creds = depositor.getPubKeyHash();
            out.writeInt(creds.length);
            out.write(creds);
            // H2: post-cut STAKE payloads carry the 32-byte RANDAO commitment.
            out.writeInt(0); // proofOfPossession length (absent in fixture)
            byte[] commitment = RandaoService.proposerCommitment(depositor);
            out.writeInt(commitment == null ? 0 : commitment.length);
            if (commitment != null) {
                out.write(commitment);
            }
        }
        tx.setData(bytes.toByteArray());
        tx.addOutput(new Coin(amount, NetworkParameters.BIGT_AI_TOKENID), depositor);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    public static Block exitBlock(NetworkParameters params, Block parent, byte[] pubkey, long height)
            throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_EXIT);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        tx.setData(("{\"pubkey\":\"" + Utils.HEX.encode(pubkey) + "\"}")
                .getBytes(StandardCharsets.UTF_8));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    public static Block beacon(NetworkParameters params, Block parent, Sha256Hash prevReward, long chainlength,
            Collection<Sha256Hash> refs) {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(prevReward, new HashSet<>(refs == null ? Set.of() : refs), chainlength)
                .toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    public static Collection<Block> list(Block... blocks) {
        Collection<Block> out = new ArrayList<>();
        for (Block b : blocks) {
            if (b != null) {
                out.add(b);
            }
        }
        return out;
    }
}
