/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
/*
 * Copyright 2011 Google Inc.
 * Copyright 2014 Andreas Schildbach
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package net.bigtai.core;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import net.bigtai.params.NetworkParameters;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;

/**
 * A collection of various utility methods that are helpful for working with the
 * Bitcoin protocol. To enable debug logging from the library, run with
 * -Dbitcoinj.logging=true on your command line.
 */
public class UtilGeneseBlock { 
	
	/**
	 * System property (or env var) naming a GenesisOutput CSV to replay into the
	 * genesis coinbase. When set, {@link #createGenesis(NetworkParameters)} mints
	 * one output per CSV row instead of the single {@code genesisPub} output.
	 */
	public static final String GENESIS_CSV_PROPERTY = "bigtangle.genesis.csv";
	public static final String GENESIS_CSV_ENV = "BIGT_AI_GENESIS_CSV";
	/** Pre-rename name, still honoured: a host that was not updated must keep the
	 *  same genesis distribution, or it would mint a different chain. */
	public static final String GENESIS_CSV_ENV_LEGACY = "BIGTANGLE_GENESIS_CSV";

	/**
	 * L1 bootstrap mint: a comma-separated list of validator pubkeys that each
	 * receive a small genesis output, so a fresh L1 chain can stake its first
	 * validators without a confirmed peg-in mint (which cannot exist before the
	 * first beacon). Ignored on a chain that mints BIG in genesis.
	 */
	public static final String L1_BOOTSTRAP_PUB_PROPERTY = "bigtangle.genesis.l1BootstrapPub";
	public static final String L1_BOOTSTRAP_PUB_ENV = "BIGT_AI_GENESIS_L1_BOOTSTRAP_PUB";
	public static final String L1_BOOTSTRAP_SAT_PROPERTY = "bigtangle.genesis.l1BootstrapSat";
	public static final String L1_BOOTSTRAP_SAT_ENV = "BIGT_AI_GENESIS_L1_BOOTSTRAP_SAT";
	/** Pre-rename names; the bootstrap set is part of the genesis hash. */
	public static final String L1_BOOTSTRAP_PUB_ENV_LEGACY = "BIGTANGLE_GENESIS_L1_BOOTSTRAP_PUB";
	public static final String L1_BOOTSTRAP_SAT_ENV_LEGACY = "BIGTANGLE_GENESIS_L1_BOOTSTRAP_SAT";
	public static final long L1_BOOTSTRAP_SAT_DEFAULT = 33_000_000_000L;

	/**
	 * L1 carry-over: a GenesisOutput CSV that replays the pre-reset L1 ledger
	 * (one row per unspent holder address) into the fresh genesis coinbase.
	 * Valid only on a chain that does NOT mint BIG in genesis; it replaces the
	 * bootstrap distribution. Every node must use the identical file or the
	 * genesis hash differs and P2P rejects the peer.
	 */
	public static final String L1_CARRYOVER_CSV_PROPERTY = "bigtangle.genesis.l1CarryoverCsv";
	public static final String L1_CARRYOVER_CSV_ENV = "BIGT_AI_GENESIS_L1_CARRYOVER_CSV";

    public static void add(NetworkParameters params, BigInteger amount, String account, Transaction coinbase) {
        // amount, many public keys
        String[] list = account.split(",");
        Coin base = new Coin(amount,NetworkParameters. BIGT_AI_TOKENID);
        List<PQKey> keys = new ArrayList<>();
        for (String s : list) {
            byte[] pubBytes = Utils.HEX.decode(s.trim());
            // Legacy EC pubkeys (0x02/0x03/0x04 prefix, 33-65 bytes) - wrap in KeyBundle
            if (pubBytes.length > 0 && (pubBytes[0] == 0x02 || pubBytes[0] == 0x03 || pubBytes[0] == 0x04)) {
                List<net.bigtai.crypto.pq.KeyBundle.Entry> entries = new ArrayList<>();
                entries.add(new net.bigtai.crypto.pq.KeyBundle.Entry(
                    net.bigtai.crypto.pq.PQConstants.ALG_ML_DSA_87, pubBytes));
                net.bigtai.crypto.pq.KeyBundle bundle = new net.bigtai.crypto.pq.KeyBundle(entries);
                keys.add(net.bigtai.core.PQKey.fromPublicOnly(bundle));
            } else {
                keys.add(PQKey.fromPublicOnly(pubBytes));
            }
        }
	        if (keys.size() <= 1) {
	            coinbase.addOutput(new TransactionOutput(params, coinbase, base,
	                    ScriptBuilder.createOutputScript(PQKey.fromPublicOnly(keys.get(0).getPubKey())).getProgram()));
	        } else {
	            Script scriptPubKey = ScriptBuilder.createMultiSigOutputScript(keys.size() - 1, keys);
	            coinbase.addOutput(new TransactionOutput(params, coinbase, base, scriptPubKey.getProgram()));
	        }
	    }

	/**
	 * A single genesis distribution entry: mint {@code amount} BIG (smallest
	 * units) to either a base58 {@code address} or a {@code pubkeyHex} (exactly
	 * one of the two must be set). Used to replay a legacy balance snapshot into
	 * the PoS genesis coinbase.
	 */
	public static class GenesisOutput {
	    public final BigInteger amount;
	    public final String address;
	    public final String pubkeyHex;

	    public GenesisOutput(BigInteger amount, String address, String pubkeyHex) {
	        this.amount = amount;
	        this.address = address;
	        this.pubkeyHex = pubkeyHex;
	    }

	    public static GenesisOutput toAddress(BigInteger amount, String base58Address) {
	        return new GenesisOutput(amount, base58Address, null);
	    }

	    public static GenesisOutput toPubkey(BigInteger amount, String pubkeyHex) {
	        return new GenesisOutput(amount, null, pubkeyHex);
	    }
	}

	/**
	 * Creates the genesis block minting the total BIG supply to
	 * {@code params.genesisPub} (single key or M-of-N multisig), as before.
	 *
	 * <p>If a GenesisOutput CSV is configured via {@value #GENESIS_CSV_PROPERTY}
	 * (or {@value #GENESIS_CSV_ENV}), the CSV distribution is used instead.
	 *
	 * <p>For a chain whose genesis does not mint BIG (an L1), a pre-reset ledger
	 * can be replayed via {@value #L1_CARRYOVER_CSV_PROPERTY} /
	 * {@value #L1_CARRYOVER_CSV_ENV}; that replaces the bootstrap distribution
	 * below. Without a carry-over, a small bootstrap distribution can be
	 * configured via {@value #L1_BOOTSTRAP_PUB_PROPERTY} /
	 * {@value #L1_BOOTSTRAP_PUB_ENV}; it funds the first validators so they can
	 * stake and produce the first beacon.
	 */
	public static Block createGenesis(NetworkParameters params) {
	    String csv = System.getProperty(GENESIS_CSV_PROPERTY);
	    if (csv == null || csv.trim().isEmpty())
	        csv = System.getenv(GENESIS_CSV_ENV);
	    if (csv == null || csv.trim().isEmpty())
	        csv = System.getenv(GENESIS_CSV_ENV_LEGACY);
	    if (csv != null && !csv.trim().isEmpty()) {
	        // The generic CSV is the L0 full-supply distribution. On an L1 it is
	        // always a mistake: BIG must come from the carry-over or a peg-in.
	        if (!params.genesisMintsBIG()) {
	            throw new IllegalStateException("chain " + params.getChainId()
	                    + " must not mint a generic genesis distribution (L0-only); use "
	                    + L1_CARRYOVER_CSV_PROPERTY + " for an L1 carry-over");
	        }
	        return createGenesis(params, loadGenesisOutputsFromCsv(csv.trim()));
	    }
	    if (!params.genesisMintsBIG()) {
	        String carryover = firstNonBlank(System.getProperty(L1_CARRYOVER_CSV_PROPERTY),
	                System.getenv(L1_CARRYOVER_CSV_ENV));
	        if (carryover != null) {
	            if (!params.genesisCarryoverAllowed()) {
	                throw new IllegalStateException("chain " + params.getChainId()
	                        + " does not allow a genesis carry-over; only an opted-in L1 may set "
	                        + L1_CARRYOVER_CSV_PROPERTY);
	            }
	            List<GenesisOutput> distribution = loadGenesisOutputsFromCsv(carryover);
	            validateCarryover(distribution, carryover);
	            return buildGenesis(params, distribution);
	        }
	    }
	    List<GenesisOutput> bootstrap = l1BootstrapOutputs(params);
	    if (!bootstrap.isEmpty())
	        return buildGenesis(params, bootstrap);
	    return buildGenesis(params, null);
	}

	/**
	 * Reject a corrupt carry-over before it becomes a genesis hash. An empty
	 * file would silently create a chain with no BIG at all, and a zero/negative
	 * output would make the coinbase invalid.
	 */
	private static void validateCarryover(List<GenesisOutput> distribution, String path) {
	    if (distribution.isEmpty()) {
	        throw new IllegalArgumentException("L1 carry-over CSV has no rows: " + path);
	    }
	    for (GenesisOutput out : distribution) {
	        if (out.amount == null || out.amount.signum() <= 0) {
	            throw new IllegalArgumentException("L1 carry-over CSV has a non-positive amount: " + path);
	        }
	        boolean hasAddress = out.address != null && !out.address.isBlank();
	        boolean hasPubkey = out.pubkeyHex != null && !out.pubkeyHex.isBlank();
	        if (!hasAddress && !hasPubkey) {
	            throw new IllegalArgumentException("L1 carry-over CSV row has no address or pubkey: " + path);
	        }
	    }
	}

	/**
	 * Creates the genesis block. If {@code distribution} is non-empty, the
	 * coinbase emits one output per entry (amount + base58 address or pubkey);
	 * otherwise it falls back to the legacy single/multisig {@code genesisPub}
	 * output minting the total supply. Only a chain with
	 * {@link NetworkParameters#genesisMintsBIG()} may mint a caller-supplied
	 * distribution through this entry point: an L1 carry-over is loaded from
	 * {@value #L1_CARRYOVER_CSV_PROPERTY} by {@link #createGenesis(NetworkParameters)}
	 * and is never accepted through here.
	 */
	public static Block createGenesis(NetworkParameters params, List<GenesisOutput> distribution) {
	    if (distribution != null && !distribution.isEmpty() && !params.genesisMintsBIG()) {
	        throw new IllegalStateException("chain " + params.getChainId()
	                + " must not mint BIG in genesis (genesis distribution CSV is L0-only)");
	    }
	    return buildGenesis(params, distribution);
	}

	private static Block buildGenesis(NetworkParameters params, List<GenesisOutput> distribution) {
	    Block genesisBlock =   Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
	    		BlockType.BLOCKTYPE_INITIAL.name(), 0, 0);
	    genesisBlock.setTime(1532896109L); 
	    Transaction coinbase = new Transaction(params);
	    final ScriptBuilder inputBuilder = new ScriptBuilder();
	    inputBuilder.data(params.getChainId().getBytes(StandardCharsets.UTF_8));
	    inputBuilder.data(params.genesisTag().getBytes(StandardCharsets.UTF_8));
	    // The bootstrap validator list is consensus input, not local config: two
	    // nodes that configure different lists must derive different genesis
	    // hashes and be refused at the P2P handshake instead of forking at the
	    // first beacon. Unset lists add nothing, so a chain that never used the
	    // mechanism keeps its historical genesis hash.
	    String validatorDigest = GenesisValidators.configuredDigest();
	    if (!validatorDigest.isEmpty()) {
	        inputBuilder.data(("validators:" + validatorDigest).getBytes(StandardCharsets.UTF_8));
	    }
	    // VX-5: the genesis-fixed anchor signer set is consensus input too. Two
	    // nodes that authorize different keys for an L1 chain must derive
	    // different genesis hashes and be refused at the P2P handshake instead
	    // of disagreeing about CROSSTANGLE validity later.
	    String anchorDigest = params.anchorSignersDigest();
	    if (!anchorDigest.isEmpty()) {
	        inputBuilder.data(("anchors:" + anchorDigest).getBytes(StandardCharsets.UTF_8));
	    }
	    // Item 2 (2026-12-19 review): the bridge vault scripts decide which
	    // CROSSTANGLE blocks are protocol messages, so they are consensus input
	    // and must change the genesis hash like the anchor signers.
	    String vaultDigest = params.bridgeVaultDigest();
	    if (!vaultDigest.isEmpty()) {
	        inputBuilder.data(("bridgevault:" + vaultDigest).getBytes(StandardCharsets.UTF_8));
	    }
	    // C1 (2026-12-26 review): the pre-reset bridge lock list is consensus
	    // input. Empty lists add nothing so a chain that never carried BIG over
	    // keeps its historical genesis hash; changing one row changes the hash.
	    String lockDigest = params.bridgeGenesisLocksDigest();
	    if (!lockDigest.isEmpty()) {
	        inputBuilder.data(("bridgelocks:" + lockDigest).getBytes(StandardCharsets.UTF_8));
	    }
	    coinbase.addInput(  TransactionInput.fromScriptBytes(params, coinbase, inputBuilder.build().getProgram())); 
	    RewardInfo rewardInfo = new RewardInfo(Sha256Hash.ZERO_HASH,
	            new HashSet<>(), 0L);
	
	    coinbase.setData(rewardInfo.toByteArray());
	    if (distribution != null && !distribution.isEmpty()) {
	        for (GenesisOutput out : distribution)
	            addOutput(params, out, coinbase);
	    } else if (params.genesisMintsBIG()) {
	        add(params, NetworkParameters.BigtaiCoinTotal, params.genesisPub, coinbase);
	    }
	    genesisBlock.addTransaction(coinbase);
	    genesisBlock.setHeight(0);
	    return genesisBlock;
	}

	/**
	 * L1 bootstrap outputs, read from a system property or env var (the deploy
	 * scripts set the env for every node). Must be identical on all nodes: the
	 * genesis hash depends on it. Empty when the chain mints BIG or nothing is
	 * configured.
	 */
	private static List<GenesisOutput> l1BootstrapOutputs(NetworkParameters params) {
	    if (params.genesisMintsBIG())
	        return List.of();
	    String pubs = firstNonBlank(System.getProperty(L1_BOOTSTRAP_PUB_PROPERTY),
	            System.getenv(L1_BOOTSTRAP_PUB_ENV));
	    if (pubs == null)
	        pubs = firstNonBlank(System.getenv(L1_BOOTSTRAP_PUB_ENV_LEGACY), null);
	    if (pubs == null)
	        return List.of();
	    String satText = firstNonBlank(System.getProperty(L1_BOOTSTRAP_SAT_PROPERTY),
	            System.getenv(L1_BOOTSTRAP_SAT_ENV));
	    if (satText == null)
	        satText = firstNonBlank(System.getenv(L1_BOOTSTRAP_SAT_ENV_LEGACY), null);
	    long sat = L1_BOOTSTRAP_SAT_DEFAULT;
	    if (satText != null) {
	        try {
	            sat = Long.parseLong(satText.trim());
	        } catch (NumberFormatException e) {
	            throw new IllegalArgumentException("invalid L1 bootstrap sat amount: " + satText, e);
	        }
	    }
	    if (sat <= 0)
	        throw new IllegalArgumentException("L1 bootstrap amount must be positive");
	    List<GenesisOutput> outputs = new ArrayList<>();
	    for (String pub : pubs.split(",")) {
	        if (!pub.isBlank())
	            outputs.add(GenesisOutput.toPubkey(BigInteger.valueOf(sat), pub.trim()));
	    }
	    return outputs;
	}

	private static String firstNonBlank(String a, String b) {
	    if (a != null && !a.isBlank())
	        return a.trim();
	    if (b != null && !b.isBlank())
	        return b.trim();
	    return null;
	}

    private static void addOutput(NetworkParameters params, GenesisOutput out, Transaction coinbase) {
	    Coin base = new Coin(out.amount, NetworkParameters.BIGT_AI_TOKENID);
	    Script script;
	    if (out.pubkeyHex != null) {
	        byte[] pubBytes = Utils.HEX.decode(out.pubkeyHex.trim());
	        PQKey key;
	        // Legacy EC pubkeys (0x02/0x03/0x04 prefix) - wrap in KeyBundle
	        if (pubBytes.length > 0 && (pubBytes[0] == 0x02 || pubBytes[0] == 0x03 || pubBytes[0] == 0x04)) {
	            List<net.bigtai.crypto.pq.KeyBundle.Entry> entries = new ArrayList<>();
	            entries.add(new net.bigtai.crypto.pq.KeyBundle.Entry(
	                net.bigtai.crypto.pq.PQConstants.ALG_ML_DSA_87, pubBytes));
	            net.bigtai.crypto.pq.KeyBundle bundle = new net.bigtai.crypto.pq.KeyBundle(entries);
	            key = PQKey.fromPublicOnly(bundle);
	        } else {
	            key = PQKey.fromPublicOnly(pubBytes);
	        }
	        script = ScriptBuilder.createOutputScript(key);
	    } else {
	        script = ScriptBuilder.createOutputScript(Address.fromBase58(params, out.address));
	    }
	    coinbase.addOutput(new TransactionOutput(params, coinbase, base, script.getProgram()));
	}

	/**
	 * Parses a GenesisOutput CSV into a distribution list. The CSV has a header
	 * row and columns {@code address,pubkey,value} — the {@code pubkey} column
	 * may be empty for address-only rows. Row order is preserved so the genesis
	 * hash is deterministic for a given file.
	 */
	public static List<GenesisOutput> loadGenesisOutputsFromCsv(String path) {
	    List<GenesisOutput> outputs = new ArrayList<>();
	    try (BufferedReader reader = new BufferedReader(new FileReader(path))) {
	        String line;
	        boolean header = true;
	        while ((line = reader.readLine()) != null) {
	            line = line.trim();
	            if (line.isEmpty())
	                continue;
	            if (header) {
	                header = false;
	                continue;
	            }
	            String[] cols = line.split(",", -1);
	            String address = cols.length > 0 ? cols[0].trim() : "";
	            String pubkey = cols.length > 1 ? cols[1].trim() : "";
	            BigInteger value = cols.length > 2 ? new BigInteger(cols[2].trim()) : BigInteger.ZERO;
	            if (!pubkey.isEmpty())
	                outputs.add(GenesisOutput.toPubkey(value, pubkey));
	            else
	                outputs.add(GenesisOutput.toAddress(value, address));
	        }
	    } catch (IOException e) {
	        throw new RuntimeException("Failed to load genesis distribution CSV: " + path, e);
	    }
	    return outputs;
	}

}
