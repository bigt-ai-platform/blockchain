package net.bigtai.bridge;

import java.math.BigInteger;

import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.BridgeBurnFeePolicy;

/** Bridge implementation of the server-core fee seam: a BIG burn is not fee. */
public final class BridgeBurnFeePolicyImpl implements BridgeBurnFeePolicy {

    @Override
    public BigInteger burnedBigAmount(Transaction tx, NetworkParameters params) {
        if (tx == null || params == null || tx.getData() == null
                || !BridgeBurnInfo.DATA_CLASS.equals(tx.getDataClassName())) {
            return BigInteger.ZERO;
        }
        try {
            BridgeBurnInfo info = BridgeBurnInfo.fromBytes(tx.getData());
            if (info.getAmount() <= 0 || info.getTokenIdHex() == null
                    || !info.getTokenIdHex().equalsIgnoreCase(
                            NetworkParameters.BIGT_AI_TOKENID_STRING)) {
                return BigInteger.ZERO;
            }
            return BigInteger.valueOf(info.getAmount());
        } catch (Exception malformed) {
            return BigInteger.ZERO;
        }
    }
}
