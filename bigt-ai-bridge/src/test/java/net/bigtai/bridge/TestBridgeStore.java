package net.bigtai.bridge;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.UTXO;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.data.VaultRecord;
import net.bigtai.store.BlockStoreInterface;

/**
 * Small stateful proxy store shared by the bridge regression tests. It models
 * only the state those tests touch (blocks, vault rows, pos_state and anchor
 * rows) so the tests stay hermetic without PostgreSQL.
 */
public final class TestBridgeStore {

    public final Map<Sha256Hash, Block> blocks = new HashMap<>();
    public final java.util.Set<Sha256Hash> confirmedBlocks = new java.util.HashSet<>();
    public final Map<String, UTXO> outputs = new HashMap<>();
    public final Map<String, byte[]> posState = new HashMap<>();
    public final List<VaultRecord> vaults = new ArrayList<>();
    public final Map<Sha256Hash, AnchorRecord> anchors = new LinkedHashMap<>();
    public final Map<Sha256Hash, net.bigtai.core.BlockEvaluation> evaluations = new HashMap<>();
    public final Map<Sha256Hash, net.bigtai.server.data.TransactionStatusRecord> txStatuses =
            new HashMap<>();
    public final Map<Long, TXReward> rewards = new HashMap<>();
    public TXReward maxReward;
    public NetworkParameters params;

    public BlockStoreInterface proxy() {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                TestBridgeStore.class.getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    String name = method.getName();
                    switch (name) {
                        case "get":
                            return blocks.get(args[0]);
                        case "isBlockConfirmed":
                            return confirmedBlocks.contains(args[0]);
                        case "getTransactionOutput": {
                            String key = args[0] + ":" + args[1] + ":" + args[2];
                            return outputs.get(key);
                        }
                        case "put":
                            blocks.put(((Block) args[0]).getHash(), (Block) args[0]);
                            return null;
                        case "getPosState":
                            return posState.get(args[0] + "\u0000" + args[1]);
                        case "savePosState": {
                            byte[] copy = (byte[]) args[2];
                            posState.put(args[0] + "\u0000" + args[1],
                                    copy == null ? null : java.util.Arrays.copyOf(copy, copy.length));
                            return null;
                        }
                        case "deletePosState":
                            posState.remove(args[0] + "\u0000" + args[1]);
                            return null;
                        case "getPosStateByServicePrefix": {
                            String service = (String) args[0];
                            String prefix = (String) args[1];
                            Map<String, byte[]> out = new HashMap<>();
                            for (Map.Entry<String, byte[]> entry : posState.entrySet()) {
                                String key = entry.getKey();
                                int sep = key.indexOf('\u0000');
                                if (sep <= 0) {
                                    continue;
                                }
                                String svc = key.substring(0, sep);
                                String k = key.substring(sep + 1);
                                if (svc.equals(service) && k.startsWith(prefix)) {
                                    out.put(k, entry.getValue());
                                }
                            }
                            return out;
                        }
                        case "getPosStateByServicePrefixLimit": {
                            String service = (String) args[0];
                            String prefix = (String) args[1];
                            int limit = (Integer) args[2];
                            List<Map.Entry<String, byte[]>> matched = new ArrayList<>();
                            for (Map.Entry<String, byte[]> entry : posState.entrySet()) {
                                String key = entry.getKey();
                                int sep = key.indexOf('\u0000');
                                if (sep <= 0) {
                                    continue;
                                }
                                String svc = key.substring(0, sep);
                                String k = key.substring(sep + 1);
                                if (svc.equals(service) && k.startsWith(prefix)) {
                                    matched.add(Map.entry(k, entry.getValue()));
                                }
                            }
                            matched.sort(Map.Entry.comparingByKey());
                            Map<String, byte[]> out = new java.util.LinkedHashMap<>();
                            for (Map.Entry<String, byte[]> entry : matched) {
                                if (out.size() >= limit) {
                                    break;
                                }
                                out.put(entry.getKey(), entry.getValue());
                            }
                            return out;
                        }
                        case "getVaultUTXOsByChainId": {
                            List<VaultRecord> out = new ArrayList<>();
                            for (VaultRecord v : vaults) {
                                if (v.getChainId().equals(args[0]) && v.isSpent() == (Boolean) args[1]) {
                                    out.add(v);
                                }
                            }
                            return out;
                        }
                        case "saveVaultUTXO": {
                            VaultRecord v = (VaultRecord) args[0];
                            vaults.removeIf(row -> row.getChainId().equals(v.getChainId())
                                    && row.getUtxoBlockHash().equals(v.getUtxoBlockHash())
                                    && row.getUtxoIndex() == v.getUtxoIndex());
                            vaults.add(v);
                            return null;
                        }
                        case "deleteVaultUTXO":
                            vaults.removeIf(v -> v.getChainId().equals(args[0])
                                    && v.getUtxoBlockHash().equals(args[1])
                                    && v.getUtxoIndex() == (Long) args[2]);
                            return null;
                        case "markVaultUTXOSpent": {
                            setVaultSpent(args[0], args[1], args[2], true);
                            return null;
                        }
                        case "setVaultUTXOSpent": {
                            setVaultSpent(args[0], args[1], args[2], (Boolean) args[3]);
                            return null;
                        }
                        case "deleteVaultUTXOsByPegInBlockHash":
                            vaults.removeIf(v -> args[0] != null && args[0].equals(v.getPegInBlockHash()));
                            return null;
                        case "getAnchorByBlockHash":
                            return anchors.get(args[0]);
                        case "saveAnchor":
                            anchors.put(((AnchorRecord) args[0]).getBlockHash(),
                                    (AnchorRecord) args[0]);
                            return null;
                        case "upsertAnchor":
                            anchors.put(((AnchorRecord) args[0]).getBlockHash(), (AnchorRecord) args[0]);
                            return null;
                        case "updateAnchorConfirmedByBlockHash": {
                            AnchorRecord a = anchors.get(args[0]);
                            if (a != null) {
                                a.setConfirmed((Boolean) args[1]);
                            }
                            return null;
                        }
                        case "getLatestConfirmedAnchorByChainId": {
                            AnchorRecord best = null;
                            for (AnchorRecord a : anchors.values()) {
                                if (a.getChainId().equals(args[0]) && a.isConfirmed()
                                        && (best == null || a.getL1Height() > best.getL1Height())) {
                                    best = a;
                                }
                            }
                            return best;
                        }
                        case "getAllAnchors":
                            return new ArrayList<>(anchors.values());
                        case "getAnchorsByChainId": {
                            String chainId = (String) args[0];
                            long sinceHeight = (Long) args[1];
                            String sinceBlockHash = args.length == 4 ? (String) args[2] : null;
                            int limit = args.length == 4 ? (Integer) args[3] : (Integer) args[2];
                            List<AnchorRecord> out = new ArrayList<>();
                            for (AnchorRecord a : anchors.values()) {
                                if (!a.getChainId().equals(chainId)) {
                                    continue;
                                }
                                if (sinceBlockHash == null) {
                                    if (a.getL1Height() >= sinceHeight) {
                                        out.add(a);
                                    }
                                } else if (a.getL1Height() > sinceHeight
                                        || (a.getL1Height() == sinceHeight
                                                && a.getBlockHash().toString().compareTo(sinceBlockHash) > 0)) {
                                    out.add(a);
                                }
                            }
                            out.sort(Comparator.comparingLong(AnchorRecord::getL1Height)
                                    .thenComparing(a -> a.getBlockHash().toString()));
                            return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
                        }
                        case "getMaxConfirmedReward":
                            return maxReward;
                        case "getParams":
                            return params;
                        case "getRewardConfirmedAtHeight":
                            return rewards.get(args[0]);
                        case "getBlockEvaluationsByhashs":
                            return evaluations.get(args[0]);
                        case "getTransactionStatus":
                            return txStatuses.get(args[0]);
                        case "getRewardChainLength":
                            return 1L;
                        case "close":
                            return null;
                        case "toString":
                            return "TestBridgeStore";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            if (method.getReturnType() == boolean.class) {
                                return false;
                            }
                            if (method.getReturnType() == long.class) {
                                return -1L;
                            }
                            if (method.getReturnType() == int.class) {
                                return 0;
                            }
                            return null;
                    }
                });
    }

    private void setVaultSpent(Object chainId, Object utxoBlockHash, Object index, boolean spent) {
        for (VaultRecord v : vaults) {
            if (v.getChainId().equals(chainId)
                    && v.getUtxoBlockHash().equals(utxoBlockHash)
                    && v.getUtxoIndex() == (Long) index) {
                v.setSpent(spent);
            }
        }
    }
}
