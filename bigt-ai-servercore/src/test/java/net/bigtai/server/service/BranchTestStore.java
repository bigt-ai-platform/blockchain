package net.bigtai.server.service;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeBond;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.store.BlockStoreInterface;

/** Minimal in-memory store for branch-fact unit tests. */
final class BranchTestStore implements InvocationHandler {

    final NetworkParameters params;
    final Map<Sha256Hash, Block> blocks = new LinkedHashMap<>();
    final Map<Sha256Hash, BlockEvaluation> evaluations = new LinkedHashMap<>();
    final Set<Sha256Hash> pruned = new LinkedHashSet<>();
    final Map<String, byte[]> pos = new LinkedHashMap<>();
    final Map<String, StakeRecord> deposits = new LinkedHashMap<>();
    final Map<String, StakeBond> bonds = new LinkedHashMap<>();
    final Map<Sha256Hash, Long> rewardChainlength = new HashMap<>();
    final Map<Sha256Hash, Sha256Hash> rewardPrevBlockHash = new HashMap<>();
    final Set<Sha256Hash> rewardConfirmed = new LinkedHashSet<>();
    final Map<Long, Sha256Hash> rewardConfirmedAtHeight = new HashMap<>();
    TXReward maxConfirmedReward;

    BranchTestStore(NetworkParameters params) {
        this.params = params;
    }

    BlockStoreInterface proxy() {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class }, this);
    }

    void putBlock(Block block, long chainlength, boolean confirmed) {
        blocks.put(block.getHash(), block);
        try {
            if (block.getTransactions() != null && !block.getTransactions().isEmpty()) {
                net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                        .parseChecked(block.getTransactions().get(0).getData());
                if (ri != null && ri.getPrevRewardHash() != null) {
                    rewardPrevBlockHash.put(block.getHash(), ri.getPrevRewardHash());
                }
            }
        } catch (Exception ignored) {
            // non-beacon fixture block
        }
        evaluations.put(block.getHash(), BlockEvaluation.build(block.getHash(), block.getHeight(),
                chainlength, 0L, 0L, 2L, confirmed));
        rewardChainlength.put(block.getHash(), chainlength);
        if (confirmed) {
            rewardConfirmed.add(block.getHash());
            rewardConfirmedAtHeight.put(chainlength, block.getHash());
        }
    }

    StakeRecord getStakeDeposit(byte[] pubkey) {
        return deposits.get(hex(pubkey));
    }

    void saveStakeDeposit(StakeRecord record) {
        deposits.put(hex(record.getPubkey()), record);
    }

    StakeBond getStakeBondByOutput(Sha256Hash blockHash, Sha256Hash txHash, long index) {
        return bonds.get(blockHash + ":" + txHash + ":" + index);
    }

    static String hex(byte[] value) {
        return java.util.HexFormat.of().formatHex(value);
    }

    static String key(String service, String key) {
        return service + "/" + key;
    }

    private static boolean startsWith(byte[] a, byte[] b) {
        if (a == null || b == null || a.length < b.length) {
            return false;
        }
        for (int i = 0; i < b.length; i++) {
            if (a[i] != b[i]) {
                return false;
            }
        }
        return true;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) {
        String name = method.getName();
        switch (name) {
            case "toString":
                return "BranchTestStore";
            case "hashCode":
                return System.identityHashCode(proxy);
            case "equals":
                return proxy == args[0];
            case "getParams":
                return params;
            case "get":
                return blocks.get((Sha256Hash) args[0]);
            case "isBlockPruned":
                return pruned.contains((Sha256Hash) args[0]);
            case "getBlockWrap": {
                Sha256Hash h = (Sha256Hash) args[0];
                Block b = blocks.get(h);
                if (b == null) {
                    return null;
                }
                BlockEvaluation ev = evaluations.get(h);
                if (ev == null) {
                    ev = BlockEvaluation.buildInitial(b);
                }
                return new BlockWrap(b, ev, params);
            }
            case "getBlockEvaluationsByhashs":
                return evaluations.get((Sha256Hash) args[0]);
            case "updateBlockEvaluationConfirmed": {
                Sha256Hash h = (Sha256Hash) args[0];
                boolean confirmed = (Boolean) args[1];
                BlockEvaluation ev = evaluations.get(h);
                if (ev != null) {
                    ev.setConfirmed(confirmed);
                }
                if (confirmed) {
                    rewardConfirmed.add(h);
                    Long cl = rewardChainlength.get(h);
                    if (cl != null) {
                        rewardConfirmedAtHeight.put(cl, h);
                    }
                } else {
                    rewardConfirmed.remove(h);
                    Long cl = rewardChainlength.get(h);
                    if (cl != null && h.equals(rewardConfirmedAtHeight.get(cl))) {
                        rewardConfirmedAtHeight.remove(cl);
                    }
                }
                return null;
            }
            case "updateBlockEvaluationConfirmedBatch": {
                @SuppressWarnings("unchecked")
                List<Sha256Hash> hashes = (List<Sha256Hash>) args[0];
                for (Sha256Hash h : hashes) {
                    BlockEvaluation ev = evaluations.get(h);
                    if (ev != null) {
                        ev.setConfirmed(true);
                    }
                    rewardConfirmed.add(h);
                    Long cl = rewardChainlength.get(h);
                    if (cl != null) {
                        rewardConfirmedAtHeight.put(cl, h);
                    }
                }
                return null;
            }
            case "getPosState":
                return pos.get(key((String) args[0], (String) args[1]));
            case "savePosState":
                pos.put(key((String) args[0], (String) args[1]), (byte[]) args[2]);
                return null;
            case "deletePosState":
                pos.remove(key((String) args[0], (String) args[1]));
                return null;
            case "getPosStateByService": {
                String service = (String) args[0];
                String prefix = service + "/";
                Map<String, byte[]> out = new LinkedHashMap<>();
                for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                    if (e.getKey().startsWith(prefix)) {
                        out.put(e.getKey().substring(prefix.length()), e.getValue());
                    }
                }
                return out;
            }
            case "getPosStateByServicePrefix": {
                String service = (String) args[0];
                String pfx = (String) args[1];
                String full = service + "/" + (pfx == null ? "" : pfx);
                Map<String, byte[]> out = new LinkedHashMap<>();
                for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                    if (e.getKey().startsWith(full)) {
                        out.put(e.getKey().substring((service + "/").length()), e.getValue());
                    }
                }
                return out;
            }
            case "getPosStateKeysByServicePrefix": {
                String service = (String) args[0];
                String pfx = (String) args[1];
                String full = service + "/" + (pfx == null ? "" : pfx);
                Set<String> out = new LinkedHashSet<>();
                for (String k : pos.keySet()) {
                    if (k.startsWith(full)) {
                        out.add(k.substring((service + "/").length()));
                    }
                }
                return out;
            }
            case "getAllStakeDeposits":
                return new ArrayList<>(deposits.values());
            case "getActiveStakeDepositsOnAncestry":
            case "getActiveStakeDepositsOnAncestryAtPosition": {
                long epoch = ((Number) args[0]).longValue();
                List<StakeRecord> out = new ArrayList<>();
                for (StakeRecord r : deposits.values()) {
                    if (r == null || r.getPubkey() == null || r.getActivatedEpoch() < 0
                            || r.getActivatedEpoch() > epoch || r.isSlashed() || r.isExiting()) {
                        continue;
                    }
                    out.add(r);
                }
                return out;
            }
            case "getActiveStakeDeposits":
                return new ArrayList<>(deposits.values());
            case "getStakeDeposit":
                return deposits.get(hex((byte[]) args[0]));
            case "saveStakeDeposit": {
                StakeRecord r = (StakeRecord) args[0];
                deposits.put(hex(r.getPubkey()), r);
                return null;
            }
            case "deleteStakeDeposit":
                deposits.remove(hex((byte[]) args[0]));
                return null;
            case "updateStakeDepositAmount": {
                StakeRecord r = deposits.get(hex((byte[]) args[0]));
                if (r != null) {
                    r.setAmount((java.math.BigInteger) args[1]);
                    if (args.length > 2) {
                        r.setBlockHash((Sha256Hash) args[2]);
                    }
                    if (args.length > 3) {
                        r.setTxHash((Sha256Hash) args[3]);
                    }
                    if (args.length > 4) {
                        r.setActivatedEpoch(((Number) args[4]).longValue());
                    }
                }
                return null;
            }
            case "getStakeBonds":
            case "getStakeBondsIncludingBurned": {
                String pub = hex((byte[]) args[0]);
                List<StakeBond> out = new ArrayList<>();
                for (StakeBond b : bonds.values()) {
                    if (b.getPubkey() != null && hex(b.getPubkey()).equals(pub)) {
                        out.add(b);
                    }
                }
                return out;
            }
            case "saveStakeBond": {
                StakeBond b = (StakeBond) args[0];
                bonds.put(b.getBlockHash() + ":" + b.getTxHash() + ":" + b.getOutputIndex(), b);
                return null;
            }
            case "getStakeBondByOutput":
                return bonds.get(args[0] + ":" + args[1] + ":" + args[2]);
            case "deleteStakeBondsByPubkey": {
                String pub = hex((byte[]) args[0]);
                bonds.values().removeIf(b -> b.getPubkey() != null && hex(b.getPubkey()).equals(pub));
                return null;
            }
            case "markStakeBondBurned": {
                StakeBond b = bonds.get(args[0] + ":" + args[1] + ":" + args[2]);
                if (b != null) {
                    b.setBurnedAt(((Number) args[3]).longValue());
                    b.setBurnedBy((Sha256Hash) args[4]);
                }
                return null;
            }
            case "clearStakeBondBurnedBy": {
                StakeBond b = bonds.get(args[0] + ":" + args[1] + ":" + args[2]);
                if (b != null && b.getBurnedBy() != null && b.getBurnedBy().equals(args[3])) {
                    b.setBurnedAt(-1L);
                    b.setBurnedBy(null);
                }
                return null;
            }
            case "getStakeBondBurns":
                return List.<Sha256Hash>of();
            case "getRewardChainLength":
                return rewardChainlength.getOrDefault((Sha256Hash) args[0], -1L);
            case "getRewardConfirmed": {
                Sha256Hash h = (Sha256Hash) args[0];
                return rewardConfirmed.contains(h) ? Boolean.TRUE : Boolean.FALSE;
            }
            case "getRewardConfirmedAtHeight": {
                long cl = ((Number) args[0]).longValue();
                Sha256Hash h = rewardConfirmedAtHeight.get(cl);
                return h == null ? null
                        : new TXReward(h, true, false, Sha256Hash.ZERO_HASH,
                                Sha256Hash.ZERO_HASH, cl);
            }
            case "getConfirmingBeacon":
                return null;
            case "getMaxConfirmedReward":
                return maxConfirmedReward;
            case "getRewardPrevBlockHash": {
                Sha256Hash durable = rewardPrevBlockHash.get((Sha256Hash) args[0]);
                if (durable != null) {
                    return durable;
                }
                Block b = blocks.get((Sha256Hash) args[0]);
                if (b == null || b.getTransactions() == null || b.getTransactions().isEmpty()) {
                    return null;
                }
                try {
                    return new net.bigtai.core.RewardInfo()
                            .parseChecked(b.getTransactions().get(0).getData()).getPrevRewardHash();
                } catch (Exception e) {
                    return null;
                }
            }
            case "getTransactionOutput":
                return null;
            case "updateTransactionOutputSpent":
            case "addUnspentTransactionOutput":
            case "updateTransactionOutputValue":
            case "deleteTransactionOutput":
                return null;
            case "updateStakeSlashing": {
                StakeRecord r = deposits.get(hex((byte[]) args[0]));
                if (r != null) {
                    r.setSlashed(true);
                    r.setWithdrawableEpoch(((Number) args[1]).longValue());
                }
                return null;
            }
            case "updateStakeExit": {
                StakeRecord r = deposits.get(hex((byte[]) args[0]));
                if (r != null) {
                    r.setExiting(true);
                    r.setWithdrawableEpoch(((Number) args[1]).longValue());
                }
                return null;
            }
            case "clearStakeExit": {
                StakeRecord r = deposits.get(hex((byte[]) args[0]));
                if (r != null) {
                    r.setExiting(false);
                }
                return null;
            }
            case "updateStakeActivation": {
                StakeRecord r = deposits.get(hex((byte[]) args[0]));
                if (r != null) {
                    r.setActivatedEpoch(((Number) args[1]).longValue());
                }
                return null;
            }
            case "releaseStakeDeposit": {
                StakeRecord r = deposits.get(hex((byte[]) args[0]));
                if (r != null) {
                    r.setActivatedEpoch(-1L);
                }
                return null;
            }
            case "getStakeBondsByBlock":
            case "getStakeDepositsByBlockHash":
            case "getStakeBlocksAbove":
                return new ArrayList<>();
            case "deleteStakeBondsByBlock":
            case "deleteStakeBond":
                return null;
            case "clearStakeSlashing": {
                StakeRecord r = deposits.get(hex((byte[]) args[0]));
                if (r != null) {
                    r.setSlashed(false);
                }
                return null;
            }
            case "setStakeLifecycleState": {
                StakeRecord r = deposits.get(hex((byte[]) args[0]));
                if (r != null) {
                    r.setSlashed((Boolean) args[1]);
                    r.setExiting((Boolean) args[2]);
                    r.setWithdrawableEpoch(((Number) args[3]).longValue());
                }
                return null;
            }
            case "remember":
                return null;
            case "deletePosStateWhere":
                return null;
            case "deletePosStateByServiceKeyRange":
                return null;
            case "appliesLeakDeltasOnAncestry":
                return Boolean.FALSE;
            default:
                throw new UnsupportedOperationException(name);
        }
    }
}
