package net.bigtai.bridge;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.Serializable;
import java.util.Objects;

import net.bigtai.core.MerkleProof;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.PQScriptUtils;
import net.bigtai.crypto.pq.SignatureBundle;
import net.bigtai.utils.Json;

/**
 * Canonical cross-chain message produced by a layer-1 node and finalised on
 * layer 0.
 *
 * <p>It commits the anchored head ({@code l1RewardHeadHash}) to a Merkle root
 * of the source chain's confirmed block hashes ({@code confirmedRoot}) via an
 * SPV proof, and may carry an embedded burn ({@link AnchorBurn}) that ties a
 * peg-out to a specific vault, recipient, amount and token. The signature
 * covers a canonical digest of ALL committed fields ({@link #canonicalDigest}),
 * so chain id, height, event id, root, proof and burn cannot be altered without
 * invalidating the signature.
 */
public class LayerAnchor implements Serializable {

    private static final long serialVersionUID = 2L;

    /**
     * Binary format version. 2 = canonical (eventId, spvProof, burn list):
     * one anchor at a height can carry multiple confirmed burn events (H3),
     * each covered by the same anchor signature. Version 1 remains readable.
     */
    private static final byte FORMAT_VERSION = 3;
    private static final byte FORMAT_VERSION_V2 = 2;
    private static final byte FORMAT_VERSION_V1 = 1;

    /**
     * V4 (2026-12-17 review): hard caps on length-prefixed anchor fields. The
     * parser must never allocate a length the payload cannot contain, and
     * signature verification must be bounded independently of the input.
     */
    private static final int MAX_ANCHOR_FIELD = 1 << 20;
    private static final int MAX_PROOF_FIELD = 1 << 20;
    private static final int MAX_BURN_FIELD = 1 << 16;
    private static final int MAX_BURNS = 64;
    private static final int MAX_SIGNATURE_FIELD = 1 << 16;
    private static final int MAX_SIGNATURES = 64;
    private static final int MAX_QUORUM_KEYS = 64;
    private static final int MAX_QUORUM_SIGNATURES = 64;
    private static final int MAX_CERTIFICATES = 256;
    private static final int MAX_CERTIFICATE_BYTES = 1 << 20;
    private static final int MAX_BURN_PROOFS = 64;
    private static final int MAX_BURN_PROOF_BYTES = 48 * 1024 * 1024;

    /** V4: a declared field length must fit the remaining bytes and a hard cap. */
    private static int checkedLength(int length, int available, int cap) throws IOException {
        if (length < 0 || length > cap || length > available) {
            throw new IOException("invalid anchor field length " + length);
        }
        return length;
    }

    private String chainId;
    private String eventId;
    private Sha256Hash l1RewardHeadHash;
    private long l1Height;
    private Sha256Hash confirmedRoot;
    private byte[] signature;
    private java.util.List<byte[]> signatures = new java.util.ArrayList<>();
    private MerkleProof spvProof;
    private AnchorBurn burn;
    /** Additional burns after {@link #burn} (the first burn). */
    private java.util.List<AnchorBurn> extraBurns = new java.util.ArrayList<>();
    /**
     * Light-client checkpoint epoch for format v3 anchors. -1 keeps the v2
     * layout (legacy fixed-signer anchors used by unit fixtures).
     */
    private long checkpointEpoch = -1L;
    private java.util.List<net.bigtai.bridge.lightclient.BridgeCheckpointCertificate> certificates =
            new java.util.ArrayList<>();
    private java.util.List<net.bigtai.bridge.lightclient.BridgeBlockProof> burnProofs =
            new java.util.ArrayList<>();

    public LayerAnchor() {
    }

    /** Backward-compatible constructor (no event id, proof or burn). */
    public LayerAnchor(String chainId, Sha256Hash l1RewardHeadHash, long l1Height, Sha256Hash confirmedRoot,
            byte[] signature, MerkleProof spvProof) {
        this(chainId, chainId + ":" + l1Height, l1RewardHeadHash, l1Height, confirmedRoot, signature, spvProof, null);
    }

    public LayerAnchor(String chainId, String eventId, Sha256Hash l1RewardHeadHash, long l1Height,
            Sha256Hash confirmedRoot, byte[] signature, MerkleProof spvProof) {
        this(chainId, eventId, l1RewardHeadHash, l1Height, confirmedRoot, signature, spvProof, null);
    }

    public LayerAnchor(String chainId, String eventId, Sha256Hash l1RewardHeadHash, long l1Height,
            Sha256Hash confirmedRoot, byte[] signature, MerkleProof spvProof, AnchorBurn burn) {
        this.chainId = chainId;
        this.eventId = eventId;
        this.l1RewardHeadHash = l1RewardHeadHash;
        this.l1Height = l1Height;
        this.confirmedRoot = confirmedRoot;
        this.signature = signature;
        this.spvProof = spvProof;
        this.burn = burn;
    }

    public String getChainId() {
        return chainId;
    }

    public void setChainId(String chainId) {
        this.chainId = chainId;
    }

    public String getEventId() {
        return eventId;
    }

    public void setEventId(String eventId) {
        this.eventId = eventId;
    }

    public Sha256Hash getL1RewardHeadHash() {
        return l1RewardHeadHash;
    }

    public void setL1RewardHeadHash(Sha256Hash l1RewardHeadHash) {
        this.l1RewardHeadHash = l1RewardHeadHash;
    }

    public long getL1Height() {
        return l1Height;
    }

    public void setL1Height(long l1Height) {
        this.l1Height = l1Height;
    }

    public Sha256Hash getConfirmedRoot() {
        return confirmedRoot;
    }

    public void setConfirmedRoot(Sha256Hash confirmedRoot) {
        this.confirmedRoot = confirmedRoot;
    }

    public byte[] getSignature() {
        return signature;
    }

    public void setSignature(byte[] signature) {
        this.signature = signature;
        if (signature != null && signature.length > 0) {
            signatures.add(signature);
        }
    }

    /** Adds a signer to the M-of-N quorum (each distinct authorized key counts once). */
    public void addSignature(PQKey key) {
        if (key != null) {
            signatures.add(key.sign(canonicalDigest()).serialize());
        }
    }

    public java.util.List<byte[]> getSignatures() {
        return signatures;
    }

    /**
     * M-of-N quorum check: the number of DISTINCT signatures that verify against
     * the authorized keys must be at least {@code threshold}. A single signature
     * (legacy) counts as one signer.
     */
    public boolean verifyQuorum(java.util.List<PQKey> authorizedKeys, int threshold) {
        if (authorizedKeys == null || authorizedKeys.isEmpty() || threshold <= 0) {
            return false;
        }
        int valid = 0;
        java.util.Set<String> matched = new java.util.HashSet<>();
        java.util.Set<String> seenSigners = new java.util.HashSet<>();
        java.util.Set<String> seenSignatures = new java.util.HashSet<>();
        int keyCount = 0;
        for (PQKey signer : authorizedKeys) {
            // V4: bound the work independently of the input size.
            if (signer == null || keyCount++ >= MAX_QUORUM_KEYS) {
                break;
            }
            String signerHex = Utils.HEX.encode(signer.getPublicKeyBytes());
            if (!seenSigners.add(signerHex)) {
                continue;
            }
            int sigCount = 0;
            for (byte[] sig : signatures) {
                if (sigCount++ >= MAX_QUORUM_SIGNATURES) {
                    break;
                }
                if (sig == null || sig.length == 0) {
                    continue;
                }
                // De-duplicate identical signatures: N copies must not buy N
                // verification attempts.
                if (!seenSignatures.add(signerHex + ":" + Utils.HEX.encode(sig))) {
                    continue;
                }
                try {
                    if (PQScriptUtils.verifyPQ(signer.getPublicKeyBytes(), sig, canonicalDigest())) {
                        matched.add(signerHex);
                        break;
                    }
                } catch (Exception e) {
                    // ignore bad signature
                }
            }
        }
        valid = matched.size();
        return valid >= threshold;
    }

    public MerkleProof getSpvProof() {
        return spvProof;
    }

    public void setSpvProof(MerkleProof spvProof) {
        this.spvProof = spvProof;
    }

    public AnchorBurn getBurn() {
        return burn;
    }

    public void setBurn(AnchorBurn burn) {
        this.burn = burn;
        this.extraBurns = new java.util.ArrayList<>();
    }

    /** All burn events committed by this anchor, first burn first. */
    public java.util.List<AnchorBurn> getBurns() {
        java.util.List<AnchorBurn> out = new java.util.ArrayList<>();
        if (burn != null) {
            out.add(burn);
        }
        if (extraBurns != null) {
            for (AnchorBurn b : extraBurns) {
                if (b != null) {
                    out.add(b);
                }
            }
        }
        return out;
    }

    /** Replaces the committed burn list. */
    public void setBurns(java.util.List<AnchorBurn> burns) {
        this.burn = null;
        this.extraBurns = new java.util.ArrayList<>();
        if (burns == null) {
            return;
        }
        for (AnchorBurn b : burns) {
            if (b == null) {
                continue;
            }
            if (this.burn == null) {
                this.burn = b;
            } else {
                this.extraBurns.add(b);
            }
        }
    }

    public void addBurn(AnchorBurn b) {
        if (b == null) {
            return;
        }
        if (burn == null) {
            burn = b;
        } else {
            if (extraBurns == null) {
                extraBurns = new java.util.ArrayList<>();
            }
            extraBurns.add(b);
        }
    }

    public long getCheckpointEpoch() {
        return checkpointEpoch;
    }

    public void setCheckpointEpoch(long checkpointEpoch) {
        this.checkpointEpoch = checkpointEpoch;
    }

    public java.util.List<net.bigtai.bridge.lightclient.BridgeCheckpointCertificate> getCertificates() {
        return certificates;
    }

    public void setCertificates(
            java.util.List<net.bigtai.bridge.lightclient.BridgeCheckpointCertificate> certificates) {
        this.certificates = certificates == null ? new java.util.ArrayList<>()
                : new java.util.ArrayList<>(certificates);
    }

    public void addCertificate(net.bigtai.bridge.lightclient.BridgeCheckpointCertificate certificate) {
        if (certificate != null) {
            if (certificates == null) {
                certificates = new java.util.ArrayList<>();
            }
            certificates.add(certificate);
        }
    }

    public java.util.List<net.bigtai.bridge.lightclient.BridgeBlockProof> getBurnProofs() {
        return burnProofs;
    }

    public void setBurnProofs(
            java.util.List<net.bigtai.bridge.lightclient.BridgeBlockProof> burnProofs) {
        this.burnProofs = burnProofs == null ? new java.util.ArrayList<>()
                : new java.util.ArrayList<>(burnProofs);
    }

    public void addBurnProof(net.bigtai.bridge.lightclient.BridgeBlockProof proof) {
        if (proof != null) {
            if (burnProofs == null) {
                burnProofs = new java.util.ArrayList<>();
            }
            burnProofs.add(proof);
        }
    }

    private byte formatVersion() {
        return (checkpointEpoch >= 0 || (certificates != null && !certificates.isEmpty())
                || (burnProofs != null && !burnProofs.isEmpty()))
                ? FORMAT_VERSION : FORMAT_VERSION_V2;
    }

    /**
     * Canonical digest over all committed fields EXCEPT the signature. A valid
     * signature over this digest binds chainId, eventId, head hash, height,
     * confirmed root, SPV proof and burn together.
     */
    public Sha256Hash canonicalDigest() {
        return Sha256Hash.of(serializeCommitted());
    }

    public SignatureBundle sign(PQKey key) {
        return key.sign(canonicalDigest());
    }

    public boolean verifySignature(PQKey signer) {
        if (signature == null || signature.length == 0) {
            return false;
        }
        return PQScriptUtils.verifyPQ(signer.getPublicKeyBytes(), signature, canonicalDigest());
    }

    /**
     * Serializes every committed field except the signature. The digest of this
     * payload is what the signer signs and the verifier checks.
     */
    private byte[] serializeCommitted() {
        try {
            byte version = formatVersion();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(baos);
            dos.writeByte(version);
            dos.writeUTF(chainId != null ? chainId : "");
            dos.writeUTF(eventId != null ? eventId : "");
            dos.write(l1RewardHeadHash != null ? l1RewardHeadHash.getBytes() : new byte[32]);
            dos.writeLong(l1Height);
            if (confirmedRoot != null) {
                dos.write(1);
                dos.write(confirmedRoot.getBytes());
            } else {
                dos.write(0);
            }
            if (spvProof != null) {
                byte[] proofBytes = spvProof.toByteArray();
                dos.writeInt(proofBytes.length);
                dos.write(proofBytes);
            } else {
                dos.writeInt(0);
            }
            java.util.List<AnchorBurn> committedBurns = getBurns();
            if (committedBurns.size() > MAX_BURNS) {
                throw new IOException("too many anchor burns: " + committedBurns.size());
            }
            dos.writeInt(committedBurns.size());
            for (AnchorBurn b : committedBurns) {
                byte[] burnBytes = b.toByteArray();
                dos.writeInt(burnBytes.length);
                dos.write(burnBytes);
            }
            if (version >= FORMAT_VERSION) {
                dos.writeLong(checkpointEpoch);
                java.util.List<net.bigtai.bridge.lightclient.BridgeCheckpointCertificate> certs =
                        certificates == null ? java.util.Collections.emptyList() : certificates;
                if (certs.size() > MAX_CERTIFICATES) {
                    throw new IOException("too many anchor certificates: " + certs.size());
                }
                dos.writeInt(certs.size());
                for (net.bigtai.bridge.lightclient.BridgeCheckpointCertificate cert : certs) {
                    byte[] certBytes = cert.toByteArray();
                    if (certBytes.length > MAX_CERTIFICATE_BYTES) {
                        throw new IOException("anchor certificate too large: " + certBytes.length);
                    }
                    dos.writeInt(certBytes.length);
                    dos.write(certBytes);
                }
                java.util.List<net.bigtai.bridge.lightclient.BridgeBlockProof> proofs =
                        burnProofs == null ? java.util.Collections.emptyList() : burnProofs;
                if (proofs.size() > MAX_BURN_PROOFS) {
                    throw new IOException("too many anchor burn proofs: " + proofs.size());
                }
                dos.writeInt(proofs.size());
                for (net.bigtai.bridge.lightclient.BridgeBlockProof proof : proofs) {
                    byte[] proofBytes = proof.toByteArray();
                    if (proofBytes.length > MAX_BURN_PROOF_BYTES) {
                        throw new IOException("anchor burn proof too large: " + proofBytes.length);
                    }
                    dos.writeInt(proofBytes.length);
                    dos.write(proofBytes);
                }
            }
            dos.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    public byte[] toByteArray() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);
        dos.write(serializeCommitted());
        if (signature != null) {
            dos.writeInt(signature.length);
            dos.write(signature);
        } else {
            dos.writeInt(0);
        }
        // Additional M-of-N signers (the primary signature above is the first).
        int extra = Math.max(0, signatures.size() - 1);
        dos.writeInt(extra);
        for (int i = 1; i < signatures.size(); i++) {
            byte[] s = signatures.get(i);
            dos.writeInt(s.length);
            dos.write(s);
        }
        dos.flush();
        return baos.toByteArray();
    }

    public static LayerAnchor parse(byte[] data) throws IOException {
        ByteArrayInputStream bais = new ByteArrayInputStream(data);
        DataInputStream dis = new DataInputStream(bais);
        LayerAnchor anchor = new LayerAnchor();
        anchor.chainId = dis.readUTF();
        byte[] hashBytes = new byte[32];
        dis.readFully(hashBytes);
        anchor.l1RewardHeadHash = Sha256Hash.wrap(hashBytes);
        anchor.l1Height = dis.readLong();
        int marker = dis.read();
        if (marker == 1) {
            byte[] rootBytes = new byte[32];
            dis.readFully(rootBytes);
            anchor.confirmedRoot = Sha256Hash.wrap(rootBytes);
        }
        int sigLen = dis.readInt();
        if (sigLen > 0) {
            anchor.signature = new byte[sigLen];
            dis.readFully(anchor.signature);
        }
        return anchor;
    }

    public static LayerAnchor parseCanonical(byte[] data) throws IOException {
        ByteArrayInputStream bais = new ByteArrayInputStream(data);
        DataInputStream dis = new DataInputStream(bais);
        int version = dis.readUnsignedByte();
        if (version != FORMAT_VERSION && version != FORMAT_VERSION_V2
                && version != FORMAT_VERSION_V1) {
            // Legacy binary layout: no version byte, chainId first.
            return parse(data);
        }
        LayerAnchor anchor = new LayerAnchor();
        anchor.chainId = dis.readUTF();
        anchor.eventId = dis.readUTF();
        byte[] hashBytes = new byte[32];
        dis.readFully(hashBytes);
        anchor.l1RewardHeadHash = Sha256Hash.wrap(hashBytes);
        anchor.l1Height = dis.readLong();
        int rootMarker = dis.read();
        if (rootMarker == 1) {
            byte[] rootBytes = new byte[32];
            dis.readFully(rootBytes);
            anchor.confirmedRoot = Sha256Hash.wrap(rootBytes);
        }
        int proofLen = checkedLength(dis.readInt(), dis.available(), MAX_PROOF_FIELD);
        if (proofLen > 0) {
            byte[] proofBytes = new byte[proofLen];
            dis.readFully(proofBytes);
            anchor.spvProof = MerkleProof.parse(proofBytes);
        }
        if (version == FORMAT_VERSION_V1) {
            int burnLen = checkedLength(dis.readInt(), dis.available(), MAX_BURN_FIELD);
            if (burnLen > 0) {
                byte[] burnBytes = new byte[burnLen];
                dis.readFully(burnBytes);
                anchor.burn = AnchorBurn.parse(burnBytes);
            }
        } else {
            int burnCount = checkedLength(dis.readInt(), dis.available(), MAX_BURNS);
            for (int i = 0; i < burnCount; i++) {
                int burnLen = checkedLength(dis.readInt(), dis.available(), MAX_BURN_FIELD);
                if (burnLen <= 0) {
                    throw new IOException("invalid empty anchor burn");
                }
                byte[] burnBytes = new byte[burnLen];
                dis.readFully(burnBytes);
                anchor.addBurn(AnchorBurn.parse(burnBytes));
            }
        }
        if (version >= FORMAT_VERSION) {
            anchor.checkpointEpoch = dis.readLong();
            if (anchor.checkpointEpoch < 0) {
                throw new IOException("invalid anchor checkpoint epoch");
            }
            int certCount = checkedLength(dis.readInt(), dis.available(), MAX_CERTIFICATES);
            for (int i = 0; i < certCount; i++) {
                int certLen = checkedLength(dis.readInt(), dis.available(), MAX_CERTIFICATE_BYTES);
                if (certLen <= 0) {
                    throw new IOException("invalid empty anchor certificate");
                }
                byte[] certBytes = new byte[certLen];
                dis.readFully(certBytes);
                anchor.certificates.add(
                        net.bigtai.bridge.lightclient.BridgeCheckpointCertificate.parse(certBytes));
            }
            int burnProofCount = checkedLength(dis.readInt(), dis.available(), MAX_BURN_PROOFS);
            for (int i = 0; i < burnProofCount; i++) {
                int burnProofLen = checkedLength(dis.readInt(), dis.available(), MAX_BURN_PROOF_BYTES);
                if (burnProofLen <= 0) {
                    throw new IOException("invalid empty anchor burn proof");
                }
                byte[] proofBytes = new byte[burnProofLen];
                dis.readFully(proofBytes);
                anchor.burnProofs.add(
                        net.bigtai.bridge.lightclient.BridgeBlockProof.parse(proofBytes));
            }
        }
        int sigLen = checkedLength(dis.readInt(), dis.available(), MAX_SIGNATURE_FIELD);
        if (sigLen > 0) {
            byte[] primary = new byte[sigLen];
            dis.readFully(primary);
            anchor.signature = primary;
            anchor.signatures.add(primary);
        }
        // Additional M-of-N signers (absent in the legacy single-signature format).
        if (dis.available() >= 4) {
            try {
                int extra = dis.readInt();
                if (extra < 0 || extra > MAX_SIGNATURES) {
                    throw new IOException("too many anchor signatures: " + extra);
                }
                for (int i = 0; i < extra && dis.available() > 0; i++) {
                    int len = checkedLength(dis.readInt(), dis.available(), MAX_SIGNATURE_FIELD);
                    byte[] s = new byte[len];
                    dis.readFully(s);
                    anchor.signatures.add(s);
                }
            } catch (IOException e) {
                throw e;
            } catch (Exception ignored) {
                // tolerate truncated legacy payloads
            }
        }
        return anchor;
    }

    public String toJson() {
        try {
            return Json.jsonmapper().writeValueAsString(this);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static LayerAnchor fromJson(String json) {
        try {
            return Json.jsonmapper().readValue(json, LayerAnchor.class);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o)
            return true;
        if (!(o instanceof LayerAnchor))
            return false;
        LayerAnchor that = (LayerAnchor) o;
        return l1Height == that.l1Height && Objects.equals(chainId, that.chainId)
                && Objects.equals(eventId, that.eventId)
                && Objects.equals(l1RewardHeadHash, that.l1RewardHeadHash)
                && Objects.equals(confirmedRoot, that.confirmedRoot)
                && checkpointEpoch == that.checkpointEpoch
                && Objects.equals(certificates, that.certificates)
                && Objects.equals(burnProofs, that.burnProofs)
                && Objects.equals(getBurns(), that.getBurns());
    }

    @Override
    public int hashCode() {
        return Objects.hash(chainId, eventId, l1RewardHeadHash, l1Height, confirmedRoot,
                checkpointEpoch, certificates, burnProofs, getBurns());
    }

    /**
     * Embedded burn message that ties a peg-out to a specific vault UTXO,
     * recipient, amount and token. Part of the anchor's canonical digest, so it
     * is covered by the anchor signature.
     */
    public static class AnchorBurn implements Serializable {
        private static final long serialVersionUID = 1L;

        /** Vault UTXO reference as {@code <blockHashHex>:<index>}. */
        private String vaultRef;
        private String recipient;
        private long amount;
        private String tokenIdHex;

        public AnchorBurn() {
        }

        public AnchorBurn(String vaultRef, String recipient, long amount, String tokenIdHex) {
            this.vaultRef = vaultRef;
            this.recipient = recipient;
            this.amount = amount;
            this.tokenIdHex = tokenIdHex;
        }

        public String getVaultRef() {
            return vaultRef;
        }

        public void setVaultRef(String vaultRef) {
            this.vaultRef = vaultRef;
        }

        public String getRecipient() {
            return recipient;
        }

        public void setRecipient(String recipient) {
            this.recipient = recipient;
        }

        public long getAmount() {
            return amount;
        }

        public void setAmount(long amount) {
            this.amount = amount;
        }

        public String getTokenIdHex() {
            return tokenIdHex;
        }

        public void setTokenIdHex(String tokenIdHex) {
            this.tokenIdHex = tokenIdHex;
        }

        public byte[] toByteArray() throws IOException {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(baos);
            dos.writeUTF(vaultRef != null ? vaultRef : "");
            dos.writeUTF(recipient != null ? recipient : "");
            dos.writeLong(amount);
            dos.writeUTF(tokenIdHex != null ? tokenIdHex : "");
            dos.flush();
            return baos.toByteArray();
        }

        public static AnchorBurn parse(byte[] data) throws IOException {
            DataInputStream dis = new DataInputStream(new ByteArrayInputStream(data));
            AnchorBurn burn = new AnchorBurn();
            burn.vaultRef = dis.readUTF();
            burn.recipient = dis.readUTF();
            burn.amount = dis.readLong();
            burn.tokenIdHex = dis.readUTF();
            return burn;
        }

        public String toJson() {
            try {
                return Json.jsonmapper().writeValueAsString(this);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        public static AnchorBurn fromJson(String json) throws IOException {
            try {
                return Json.jsonmapper().readValue(json, AnchorBurn.class);
            } catch (Exception e) {
                throw new IOException("Cannot parse AnchorBurn from JSON", e);
            }
        }

        @Override
        public boolean equals(Object o) {
            if (this == o)
                return true;
            if (!(o instanceof AnchorBurn))
                return false;
            AnchorBurn that = (AnchorBurn) o;
            return amount == that.amount && Objects.equals(vaultRef, that.vaultRef)
                    && Objects.equals(recipient, that.recipient) && Objects.equals(tokenIdHex, that.tokenIdHex);
        }

        @Override
        public int hashCode() {
            return Objects.hash(vaultRef, recipient, amount, tokenIdHex);
        }
    }
}
