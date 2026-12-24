package net.bigtai.core;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Domain-separated digest signed by source-chain validators for a bridge
 * checkpoint transition. It binds the source chain, previous checkpoint,
 * target checkpoint, next validator-set commitment and the confirmed-block
 * root that anchors transaction/event inclusion proofs.
 */
public final class BridgeCheckpointDigest {

    private static final byte[] DOMAIN =
            "bigtai/bridge-checkpoint/v1".getBytes(StandardCharsets.US_ASCII);

    private BridgeCheckpointDigest() {
    }

    public static Sha256Hash signingDigest(String chainId, long previousEpoch,
            Sha256Hash previousCheckpointHash, long epoch, Sha256Hash blockHash,
            Sha256Hash nextValidatorSetHash, Sha256Hash confirmedBlocksRoot) {
        if (chainId == null || chainId.isEmpty()) {
            throw new IllegalArgumentException("chainId is required");
        }
        if (previousCheckpointHash == null || blockHash == null
                || nextValidatorSetHash == null || confirmedBlocksRoot == null) {
            throw new IllegalArgumentException("checkpoint hashes are required");
        }
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.write(DOMAIN);
            byte[] chain = chainId.getBytes(StandardCharsets.UTF_8);
            out.writeInt(chain.length);
            out.write(chain);
            out.writeLong(previousEpoch);
            out.write(previousCheckpointHash.getBytes());
            out.writeLong(epoch);
            out.write(blockHash.getBytes());
            out.write(nextValidatorSetHash.getBytes());
            out.write(confirmedBlocksRoot.getBytes());
            out.flush();
            return Sha256Hash.of(baos.toByteArray());
        } catch (IOException e) {
            throw new IllegalStateException("cannot encode bridge checkpoint digest", e);
        }
    }
}
