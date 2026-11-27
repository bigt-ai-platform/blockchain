/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/

package net.bigtai.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import net.bigtai.crypto.pq.PQConstants;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// This object being part of a signed transaction's data legitimates it
public class ContractEventCancelInfo implements java.io.Serializable {

    private static final long serialVersionUID = 5955604810374397496L;
    private static final Logger log = LoggerFactory.getLogger(ContractEventCancelInfo.class);

    /**
     * The owner authorization is part of the transaction data, so the block
     * hash (tx hash / Merkle leaf) commits to the exact bytes the consensus
     * handler verifies. {@code Transaction.dataSignature} is deliberately not
     * used for the decision: it is excluded from the transaction hash.
     */
    private Sha256Hash blockHash;
    private byte[] signerPubKey;
    private byte[] authorization;

    public ContractEventCancelInfo() {
        super();
    }

    public ContractEventCancelInfo(Sha256Hash initialBlockHash) {
        super();

        this.blockHash = initialBlockHash;
    }

    public ContractEventCancelInfo(Sha256Hash initialBlockHash, byte[] signerPubKey, byte[] authorization) {
        this(initialBlockHash);
        this.signerPubKey = signerPubKey == null ? null : signerPubKey.clone();
        this.authorization = authorization == null ? null : authorization.clone();
    }

    /**
     * The deterministic message the owner signs to authorize cancelling this
     * event. It is independent of the cancellation transaction's own inputs
     * and of the uncommitted {@code dataSignature} field.
     */
    public static Sha256Hash authorizationHash(Sha256Hash eventBlockHash) {
        return Sha256Hash.of(("contract-event-cancel:" + eventBlockHash).getBytes(StandardCharsets.UTF_8));
    }

    public byte[] getSignerPubKey() {
        return signerPubKey == null ? null : signerPubKey.clone();
    }

    public void setSignerPubKey(byte[] signerPubKey) {
        this.signerPubKey = signerPubKey == null ? null : signerPubKey.clone();
    }

    public byte[] getAuthorization() {
        return authorization == null ? null : authorization.clone();
    }

    public void setAuthorization(byte[] authorization) {
        this.authorization = authorization == null ? null : authorization.clone();
    }

    public Sha256Hash getBlockHash() {
        return blockHash;
    }

    public void setBlockHash(Sha256Hash blockHash) {
        this.blockHash = blockHash;
    }

    public static long getSerialversionuid() {
        return serialVersionUID;
    }

    public byte[] toByteArray() {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try {
            DataOutputStream dos = new DataOutputStream(baos);
            
            dos.write(blockHash.getBytes());
            boolean hasAuthorization = signerPubKey != null && authorization != null;
            dos.writeBoolean(hasAuthorization);
            if (hasAuthorization) {
                Utils.writeNBytes(dos, signerPubKey);
                Utils.writeNBytes(dos, authorization);
            }

            dos.close();
        } catch (IOException e) {
            log.error("Failed to serialize ContractEventCancelInfo", e);
        }
        return baos.toByteArray();
    }
    
    public ContractEventCancelInfo parseDIS(DataInputStream dis) throws IOException {
        byte[] buf = new byte[Sha256Hash.LENGTH];
        dis.readFully(buf);
        blockHash = Sha256Hash.wrap(buf);
        // Old (pre-authorization) payloads end after the target hash. New ones
        // append the committed owner authorization; parsing it is optional so
        // historical blocks remain readable.
        if (dis.available() > 0) {
            boolean hasAuthorization = dis.readBoolean();
            if (hasAuthorization) {
                signerPubKey = Utils.readNBytes(dis, PQConstants.MAX_KEY_BUNDLE_BYTES);
                authorization = Utils.readNBytes(dis, PQConstants.MAX_SIGNATURE_BUNDLE_BYTES);
            }
        }

        return this;
    }

    public ContractEventCancelInfo parse(byte[] buf) throws IOException {
        ByteArrayInputStream bain = new ByteArrayInputStream(buf);
        DataInputStream dis = new DataInputStream(bain);

        parseDIS(dis);
        
        dis.close();
        bain.close();
        return this;
    }

    public ContractEventCancelInfo parseChecked(byte[] buf) {
        try {
            return parse(buf);
        } catch (IOException e) {
            // Cannot happen since checked before
            throw new RuntimeException(e);
        }
    }
}
