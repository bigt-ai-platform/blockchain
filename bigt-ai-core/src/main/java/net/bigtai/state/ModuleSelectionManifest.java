package net.bigtai.state;

import java.util.Map;
import java.util.TreeMap;

import net.bigtai.crypto.pq.PQConstants;
import net.bigtai.crypto.pq.PQSignatureProvider;

/**
 * A.13 signed module-selection manifest.
 *
 * <pre>
 * ModuleSelectionManifest {
 *   u16 version = 1
 *   str chainId
 *   u64 eraId
 *   32 genesisHash
 *   u32 moduleSetVersion
 *   u32 moduleCount
 *   for each module sorted by UTF-8 name: str moduleName || u32 moduleVersion
 *   32 parametersDigest
 *   u8  signatureAlgorithm = 1
 *   u16 signatureLen = 4627
 *   signature bytes
 * }
 * moduleSetDigest = SHA256("BIGT-MODULESET-V1" || all bytes before signatureAlgorithm)
 * </pre>
 */
public final class ModuleSelectionManifest {

    public static final int VERSION = 1;
    public static final int SIGNATURE_ALGORITHM_ML_DSA_87 = 1;
    public static final int SIGNATURE_BYTES = PQConstants.ML_DSA_87_SIGNATURE_BYTES;
    public static final String DIGEST_DOMAIN = "BIGT-MODULESET-V1";

    private ModuleSelectionManifest() {
    }

    /** Canonical manifest record with its signature. */
    public record Manifest(int version, String chainId, long eraId, byte[] genesisHash,
            int moduleSetVersion, Map<String, Integer> moduleVersions, byte[] parametersDigest,
            int signatureAlgorithm, byte[] signature) {
        public Manifest {
            genesisHash = genesisHash.clone();
            parametersDigest = parametersDigest.clone();
            signature = signature.clone();
            moduleVersions = java.util.Collections.unmodifiableMap(new TreeMap<>(moduleVersions));
        }

        /** Bytes before the signatureAlgorithm field, hashed by moduleSetDigest. */
        public byte[] signingPayload() {
            StateCodec.Writer w = new StateCodec.Writer();
            w.u16(version).str(chainId).u64(eraId).raw(genesisHash)
                    .u32(moduleSetVersion).u32(moduleVersions.size());
            for (Map.Entry<String, Integer> m : moduleVersions.entrySet()) {
                w.str(m.getKey()).u32(m.getValue());
            }
            w.raw(parametersDigest);
            return w.toBytes();
        }

        public byte[] moduleSetDigest() {
            return StateCodec.domainHash(DIGEST_DOMAIN, signingPayload());
        }

        public byte[] encode() {
            StateCodec.Writer w = new StateCodec.Writer();
            w.raw(signingPayload());
            w.u8(signatureAlgorithm).u16(signature.length).raw(signature);
            return w.toBytes();
        }

        public static Manifest decode(byte[] bytes) {
            StateCodec.Reader r = new StateCodec.Reader(bytes);
            int version = r.u16();
            String chainId = r.str();
            long eraId = r.u64();
            byte[] genesisHash = r.raw(32);
            int moduleSetVersion = (int) r.u32();
            long moduleCount = r.u32();
            if (moduleCount > 1024) {
                throw new StateCodec.MalformedEncodingException("module count out of range "
                        + moduleCount);
            }
            Map<String, Integer> modules = new TreeMap<>();
            for (long i = 0; i < moduleCount; i++) {
                String name = r.str();
                int ver = (int) r.u32();
                if (modules.put(name, ver) != null) {
                    throw new StateCodec.MalformedEncodingException("duplicate module " + name);
                }
            }
            byte[] parametersDigest = r.raw(32);
            int sigAlg = r.u8();
            int sigLen = r.u16();
            if (sigAlg != SIGNATURE_ALGORITHM_ML_DSA_87) {
                throw new StateCodec.MalformedEncodingException("unsupported signatureAlgorithm "
                        + sigAlg);
            }
            if (sigLen != SIGNATURE_BYTES) {
                throw new StateCodec.MalformedEncodingException("signatureLen " + sigLen);
            }
            byte[] signature = r.raw(SIGNATURE_BYTES);
            r.requireFinished();
            return new Manifest(version, chainId, eraId, genesisHash, moduleSetVersion, modules,
                    parametersDigest, sigAlg, signature);
        }
    }

    /** Creates and signs a manifest with the authority private key. */
    public static Manifest sign(PQSignatureProvider provider, byte[] authorityPrivateKey,
            String chainId, long eraId, byte[] genesisHash, int moduleSetVersion,
            Map<String, Integer> moduleVersions, byte[] parametersDigest) {
        Manifest unsigned = new Manifest(VERSION, chainId, eraId, genesisHash, moduleSetVersion,
                moduleVersions, parametersDigest, SIGNATURE_ALGORITHM_ML_DSA_87, new byte[0]);
        byte[] digest = unsigned.moduleSetDigest();
        byte[] signature = provider.sign(PQConstants.ALG_ML_DSA_87, authorityPrivateKey, digest);
        return new Manifest(VERSION, chainId, eraId, genesisHash, moduleSetVersion,
                moduleVersions, parametersDigest, SIGNATURE_ALGORITHM_ML_DSA_87, signature);
    }

    /** Verifies the authority signature and the chain/era/genesis/parameters binding. */
    public static void verify(PQSignatureProvider provider, Manifest manifest,
            byte[] moduleSetAuthorityPubkey, String chainId, long eraId, byte[] genesisHash,
            byte[] parametersDigest) {
        if (manifest.version() != VERSION) {
            throw new StateCodec.MalformedEncodingException("unsupported module manifest version "
                    + manifest.version());
        }
        if (!manifest.chainId().equals(chainId)
                || manifest.eraId() != eraId
                || !java.util.Arrays.equals(manifest.genesisHash(), genesisHash)
                || !java.util.Arrays.equals(manifest.parametersDigest(), parametersDigest)) {
            throw new StateCodec.MalformedEncodingException(
                    "module selection manifest chain/era/genesis/parameters mismatch");
        }
        if (manifest.moduleVersions().isEmpty()) {
            throw new StateCodec.MalformedEncodingException("module selection manifest has no modules");
        }
        if (manifest.signature().length != SIGNATURE_BYTES) {
            throw new StateCodec.MalformedEncodingException("module manifest signature length");
        }
        boolean ok = provider.verify(PQConstants.ALG_ML_DSA_87, moduleSetAuthorityPubkey,
                manifest.moduleSetDigest(), manifest.signature());
        if (!ok) {
            throw new StateCodec.MalformedEncodingException("module selection manifest signature invalid");
        }
    }

    /** schemaVersion = (format << 16) | moduleSetVersion (A.13). */
    public static int schemaVersion(int moduleSetVersion) {
        return (SnapshotConstants.SNAPSHOT_SCHEMA_FORMAT_VERSION << 16) | moduleSetVersion;
    }
}
