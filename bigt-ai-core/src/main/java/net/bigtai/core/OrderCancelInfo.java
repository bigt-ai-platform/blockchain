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

// This object being part of a signed transaction's data legitimates it
public class OrderCancelInfo implements java.io.Serializable {

    private static final long serialVersionUID = 5955604810374397496L;

    /**
     * Optional committed owner authorization. It is part of the transaction
     * data and therefore the transaction hash; {@code Transaction.dataSignature}
     * is excluded from that hash and remains only for historical replay.
     */
    private Sha256Hash blockHash;
    private byte[] signerPubKey;
    private byte[] authorization;

    public OrderCancelInfo() {
        super();
    }

    public OrderCancelInfo(Sha256Hash initialBlockHash) {
        super();

        this.blockHash = initialBlockHash;
    }

    public OrderCancelInfo(Sha256Hash initialBlockHash, byte[] signerPubKey, byte[] authorization) {
        this(initialBlockHash);
        this.signerPubKey = signerPubKey == null ? null : signerPubKey.clone();
        this.authorization = authorization == null ? null : authorization.clone();
    }

    public static Sha256Hash authorizationHash(Sha256Hash orderBlockHash) {
        return Sha256Hash.of(("order-cancel:" + orderBlockHash).getBytes(StandardCharsets.UTF_8));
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
           throw new RuntimeException(e);
        }
        return baos.toByteArray();
    }
    
    public OrderCancelInfo parseDIS(DataInputStream dis) throws IOException {
        byte[] buf = new byte[Sha256Hash.LENGTH];
        dis.readFully(buf);
        blockHash = Sha256Hash.wrap(buf);
        if (dis.available() > 0) {
            boolean hasAuthorization = dis.readBoolean();
            if (hasAuthorization) {
                signerPubKey = Utils.readNBytes(dis, PQConstants.MAX_KEY_BUNDLE_BYTES);
                authorization = Utils.readNBytes(dis, PQConstants.MAX_SIGNATURE_BUNDLE_BYTES);
            }
        }

        return this;
    }

    public OrderCancelInfo parse(byte[] buf) throws IOException {
        ByteArrayInputStream bain = new ByteArrayInputStream(buf);
        DataInputStream dis = new DataInputStream(bain);

        parseDIS(dis);
        
        dis.close();
        bain.close();
        return this;
    }

    public OrderCancelInfo parseChecked(byte[] buf) {
        try {
            return parse(buf);
        } catch (IOException e) {
            // Cannot happen since checked before
            throw new RuntimeException(e);
        }
    }
}
