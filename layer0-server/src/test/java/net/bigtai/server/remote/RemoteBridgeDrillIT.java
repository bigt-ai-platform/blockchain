package net.bigtai.server.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.core.type.TypeReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.bridge.BridgeBurnInfo;
import net.bigtai.bridge.LayerAnchor;
import net.bigtai.bridge.VaultReleaseInfo;
import net.bigtai.bridge.lightclient.BridgeBlockProof;
import net.bigtai.bridge.lightclient.BridgeCheckpointCertificate;
import net.bigtai.bridge.lightclient.BridgeLightClientState;
import net.bigtai.bridge.lightclient.BridgeLightClientStore;
import net.bigtai.bridge.lightclient.BridgeProofBundle;
import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluationDisplay;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.PQConstants;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.ReqCmd;
import net.bigtai.response.GetBalancesResponse;
import net.bigtai.response.GetBlockEvaluationsResponse;
import net.bigtai.response.GetBlockListResponse;
import net.bigtai.response.GetOutputsResponse;
import net.bigtai.response.GetTXRewardListResponse;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.utils.Json;
import net.bigtai.utils.OkHttp3Util;
import net.bigtai.wallet.FreeStandingTransactionOutput;
import net.bigtai.wallet.Wallet;

/**
 * REAL deployed L0 + L1 bridge drill (opt-in): lock on L0, mint on L1, burn on
 * L1, anchor to L0, release on L0, with an idle gap (L1 paused) between the
 * lock and the mint.
 *
 * <p>Runs against the local {@code helper/fulltest/remote.sh infra} stack
 * started with {@code BRIDGE_LIGHT_CLIENT=1} (both chains on the light-client
 * path, vault script fixed in genesis, bootstrap states supplied). It drives
 * the full round trip and checks the light-client state actually advanced
 * across the gap:</p>
 * <ol>
 *   <li>lock: {@code processPegIn} locks one whole L0 genesis UTXO to the vault
 *       for this L1 chain ({@code ordermatch}), beneficiary = the test wallet;</li>
 *   <li>idle gap: pause the L1 node for {@code bridge.drill.gapEpochs} L0
 *       finalized epochs while L0 keeps producing, then resume it. On resume
 *       the L1 node must advance its trusted L0 checkpoint across the missing
 *       epochs (certificate chain builder) and only then mint;</li>
 *   <li>mint: the wrapped bc appears on L1 at the wallet key (proof verified
 *       against the L1 light client);</li>
 *   <li>burn: a {@code BridgeBurnInfo} transaction destroys exactly the locked
 *       amount on L1 and confirms;</li>
 *   <li>C2 attack: while L0 is paused, build and confirm a hostile L1
 *       CROSSTANGLE self-anchor whose certificate chain starts at a checkpoint
 *       L0 does not trust yet and which carries the same burn;</li>
 *   <li>anchor: the L1 anchor poster embeds the confirmed burn in an anchor;
 *       after L0 resumes, a different valid anchor confirms on L0 and advances
 *       L0's light client of L1;</li>
 *   <li>release: L0's peg-out operator spends the vault UTXO to the declared
 *       recipient and the released amount confirms back at the wallet key
 *       exactly once.</li>
 * </ol>
 *
 * <p>Opt-in because it moves funds and pauses the L1 node:</p>
 * <pre>
 *   mvn -pl layer0-server -Dtest=RemoteBridgeDrillIT -Dbridge.drill=true \
 *       -Dserver.url=http://localhost:24089/ -Dl1.url=http://localhost:24086/ test
 * </pre>
 *
 * <p>Properties: {@code bridge.drill.amountSat} (default one 1e14 genesis UTXO),
 * {@code bridge.drill.gapEpochs} (default 2), {@code bridge.drill.gapMaxSec}
 * (default 1800; two L0 finalized epochs take ~13 min on the single-validator
 * local stack), {@code bridge.drill.mintTimeoutSec} (default 1800),
 * {@code bridge.drill.burnTimeoutSec} (default 1800),
 * {@code bridge.drill.anchorTimeoutSec} (default 1800),
 * {@code bridge.drill.releaseTimeoutSec} (default 1800),
 * {@code bridge.drill.proofRetryTimeoutMs} (default 60000),
 * {@code bridge.drill.baselineEpochs} (default 3, minimum 2: unchanged
 * finalized-epoch readings required before trusting the pre-lock supply
 * baseline) and {@code bridge.drill.baselineTimeoutSec} (default 3600).
 * Finality lags the head by about two epochs (a single-validator chain plus
 * the epoch-boundary reorg abstention), so the mint/anchor waits must span
 * several epochs. The burn spends the output this drill's own mint created,
 * not an older output of the same size from an earlier run.</p>
 */
public class RemoteBridgeDrillIT extends RemoteTestBase {

    private static final Logger log = LoggerFactory.getLogger(RemoteBridgeDrillIT.class);

    private static final String CHAIN_ID = System.getProperty("bridge.chainId", "ordermatch");
    private static final String BIG_TOKEN_HEX =
            Utils.HEX.encode(NetworkParameters.BIGT_AI_TOKENID);
    private static final BigInteger AMOUNT = BigInteger.valueOf(
            Long.getLong("bridge.drill.amountSat", 100000000000000L));
    private static final int GAP_EPOCHS = Math.max(1, Integer.getInteger("bridge.drill.gapEpochs", 2));
    private static final int GAP_MAX_SEC = Math.max(60, Integer.getInteger("bridge.drill.gapMaxSec", 1800));
    /** The idle-gap leg pauses the L1 node; disable to re-run the round trip quickly. */
    private static final boolean PAUSE_L1 =
            Boolean.parseBoolean(System.getProperty("bridge.drill.pauseL1", "true"));
    private static final int MINT_TIMEOUT_SEC = Math.max(120,
            Integer.getInteger("bridge.drill.mintTimeoutSec", 1800));
    private static final int RELEASE_TIMEOUT_SEC = Math.max(120,
            Integer.getInteger("bridge.drill.releaseTimeoutSec", 1800));
    /**
     * An L1 burn is batched and confirmed from L1's own chain state (the
     * batching path and {@code L1CrosstangleHandler} never consult L0, and L1
     * votes' bridge sidecars are derived from L1's own boundaries). The C2
     * step can therefore pause L0 while the burn confirms and finalizes; this
     * timeout only covers L1 finality.
     */
    private static final int BURN_TIMEOUT_SEC = Math.max(120,
            Integer.getInteger("bridge.drill.burnTimeoutSec", 1800));
    /** Time allowed for L1 to finalize the burn and accept the hostile anchor. */
    private static final int ANCHOR_TIMEOUT_SEC = Math.max(120,
            Integer.getInteger("bridge.drill.anchorTimeoutSec", 1800));
    /**
     * Bounded time for retrying {@code getBridgeProof} when L1 answers 429
     * because the drill's previous proof call is still inside the server's
     * 250 ms per-caller throttle window.
     */
    private static final long PROOF_RETRY_TIMEOUT_MS = Math.max(1000L,
            Long.getLong("bridge.drill.proofRetryTimeoutMs", BridgeProofRetry.DEFAULT_TIMEOUT_MS));
    /** Unchanged finalized-epoch readings required before trusting the pre-lock baseline. */
    private static final int BASELINE_STABLE_EPOCHS = Math.max(2,
            Integer.getInteger("bridge.drill.baselineEpochs",
                    BridgeBaselineSettler.DEFAULT_REQUIRED_STABLE_L1_EPOCHS));
    /** Bound on waiting for the pre-lock baseline to settle across delayed fee payouts. */
    private static final int BASELINE_TIMEOUT_SEC = Math.max(600,
            Integer.getInteger("bridge.drill.baselineTimeoutSec", 3600));

    @Test
    @EnabledIfSystemProperty(named = "bridge.drill", matches = "true")
    public void testLockMintBurnReleaseAcrossIdleGap() throws Exception {
        PQKey key = wallet.walletKeys(null).get(0);
        Wallet l1Wallet = Wallet.fromKeys(networkParameters, key, l1Url);

        // --- Preconditions -------------------------------------------------
        Map<?, ?> info = json(post(contextRoot + ReqCmd.getBridgeInfo.name(), Map.of()));
        assertEquals(Boolean.TRUE, info.get("active"), "L0 bridge is not active: " + info);
        String vaultAddress = String.valueOf(info.get("vaultAddress"));
        String vaultScriptHex = String.valueOf(info.get("vaultScriptHex"));
        assertTrue(vaultScriptHex.matches("[0-9a-fA-F]+"), "no vaultScriptHex: " + info);
        log.info("bridge active: vault={} script={}...", vaultAddress, vaultScriptHex.substring(0, 24));

        BridgeLightClientState l1OfL0 = bridgeState(l1Url, "L0");
        BridgeLightClientState l0OfL1 = bridgeState(contextRoot, CHAIN_ID);
        long l0FinalizedBefore = finalizedEpoch(contextRoot);
        long l0ChainLengthBeforeLock = chainLength(contextRoot);
        log.info("preconditions: L1 light-client(L0) epoch={} L0 light-client({}) epoch={} "
                        + "L0 finalizedEpoch={} chainLength={}",
                l1OfL0.getEpoch(), CHAIN_ID, l0OfL1.getEpoch(), l0FinalizedBefore,
                l0ChainLengthBeforeLock);
        assertTrue(l0FinalizedBefore >= 1, "L0 has no finalized epoch yet (epoch " + l0FinalizedBefore + ")");

        BridgeSupplyInvariant.Baseline supplyBaseline = measureSupplyBaseline(vaultAddress);
        BigInteger l0Before = confirmedBig(contextRoot, key);
        BigInteger l1Before = confirmedBig(l1Url, key);
        log.info("balances before: L0={} L1={}", l0Before, l1Before);

        // --- 1) Lock on L0 -------------------------------------------------
        UTXO source = null;
        for (UTXO u : utxos(contextRoot, key, true)) {
            if (u.getValue().getValue().equals(AMOUNT)) {
                source = u;
                break;
            }
        }
        assertNotNull(source, "no confirmed L0 BIG UTXO of " + AMOUNT + " sat");
        log.info("lock source {}:{} value={}", source.getBlockHash(), source.getIndex(), source.getValue());

        byte[] beneficiary = Utils.sha256hash160(key.getPubKey());
        Transaction lockTx = new Transaction(networkParameters);
        lockTx.setVersion(PQConstants.TX_PQ_VERSION);
        lockTx.setToAddressInSubtangle(beneficiary);
        lockTx.setDataClassName("PegInInfo");
        lockTx.setData(Json.jsonmapper().writeValueAsBytes(Map.of("chainId", CHAIN_ID)));
        FreeStandingTransactionOutput co = new FreeStandingTransactionOutput(networkParameters, source);
        lockTx.addInput(source.getBlockHash(), co);
        lockTx.getInputs().get(0).getOutpoint().connectedOutput = co;
        lockTx.addOutput(source.getValue(), new Script(Utils.HEX.decode(vaultScriptHex)));
        Sha256Hash sighash = lockTx.hashForSignature(0, source.getScript().getProgram(),
                Transaction.SigHash.ALL, false);
        lockTx.getInputs().get(0).setScriptSig(
                ScriptBuilder.createInputScriptForPQ(key.sign(sighash), key));

        Map<?, ?> lockResp = json(OkHttp3Util.post(contextRoot + ReqCmd.processPegIn.name(),
                lockTx.bitcoinSerialize()));
        Object lockCode = lockResp.get("errorcode");
        assertTrue(lockCode == null || (lockCode instanceof Number
                        && (((Number) lockCode).intValue() == 0 || ((Number) lockCode).intValue() == 100)),
                "processPegIn failed: " + lockResp);
        String lockTxId = lockTx.getHashAsString();
        log.info("lock submitted: txid={} amount={} -> L1 {}", lockTxId, AMOUNT, CHAIN_ID);

        String vaultRef = waitForVaultOutpoint(vaultAddress, lockTxId, 120);
        log.info("lock block on L0: vaultRef={} (confirmed={})", vaultRef,
                isVaultOutpointConfirmed(vaultAddress, lockTxId));

        // --- 2) Idle gap: pause L1 until L0 finality advances --------------
        long stateEpochBeforePause = bridgeState(l1Url, "L0").getEpoch();
        long finalizedDuringPause;
        long pausedSeconds = 0;
        if (PAUSE_L1) {
            List<ProcessHandle> l1Processes = l1Processes();
            assertFalse(l1Processes.isEmpty(), "no L1 server JVM found to pause");
            // Compare against L0's finalized checkpoint epoch, not the L1
            // light-client state epoch: the trusted state advances through the
            // finality-link certificate (finalized E proves via E -> E+1), so
            // its epoch is already E+1 and would otherwise demand three L0
            // finality steps for a two-epoch gap.
            long l0FinalizedBeforePause = finalizedEpoch(contextRoot);
            long targetFinalized = l0FinalizedBeforePause + GAP_EPOCHS;
            log.info("idle gap: pausing {} L1 process(es) at trusted L0 epoch {}",
                    l1Processes.size(), stateEpochBeforePause);
            long pauseStart = System.currentTimeMillis();
            pause(l1Processes, true);
            try {
                long deadline = pauseStart + GAP_MAX_SEC * 1000L;
                finalizedDuringPause = finalizedEpoch(contextRoot);
                while (System.currentTimeMillis() < deadline
                        && finalizedDuringPause < targetFinalized) {
                    Thread.sleep(3000);
                    finalizedDuringPause = finalizedEpoch(contextRoot);
                }
            } finally {
                pause(l1Processes, false);
            }
            pausedSeconds = (System.currentTimeMillis() - pauseStart) / 1000L;
            log.info("idle gap: L1 paused {}s; L0 finalized epoch {} -> {} (target {}), "
                            + "L1 trusted L0 epoch {}",
                    pausedSeconds, l0FinalizedBeforePause, finalizedDuringPause,
                    targetFinalized, stateEpochBeforePause);
            assertTrue(finalizedDuringPause >= targetFinalized,
                    "L0 finality did not advance " + GAP_EPOCHS
                            + " epochs during the idle gap (paused " + pausedSeconds + "s)");
        } else {
            finalizedDuringPause = finalizedEpoch(contextRoot);
            log.info("idle gap: skipped (bridge.drill.pauseL1=false); L0 finalized epoch {}",
                    finalizedDuringPause);
        }

        // --- 3) Mint on L1 -------------------------------------------------
        // The wrapped coins this drill mints are the ones it must burn: an
        // earlier run's output of the same size is a different (much older)
        // funding block, and burning it would test the funding window instead
        // of the peg-out round trip.
        Set<String> l1OutpointsBeforeMint = new HashSet<>();
        for (UTXO u : utxos(l1Url, key, true)) {
            l1OutpointsBeforeMint.add(outpointKey(u));
        }
        BigInteger expectedMint = l1Before.add(AMOUNT);
        BigInteger l1AfterMint = waitForBig(l1Url, key, expectedMint, MINT_TIMEOUT_SEC, "L1 mint");
        log.info("L1 mint confirmed: {} -> {} sat", l1Before, l1AfterMint);
        assertTrue(l1AfterMint.compareTo(expectedMint) >= 0,
                "L1 did not mint " + AMOUNT + " sat after the gap: " + l1AfterMint);
        BridgeLightClientState l1OfL0After = bridgeState(l1Url, "L0");
        log.info("L1 light-client(L0) epoch {} -> {} (checkpoint {})", stateEpochBeforePause,
                l1OfL0After.getEpoch(), l1OfL0After.getCheckpointHash());
        assertTrue(l1OfL0After.getEpoch() > stateEpochBeforePause,
                "L1 trusted L0 epoch did not advance across the gap: "
                        + stateEpochBeforePause + " -> " + l1OfL0After.getEpoch());

        // --- 4) Burn on L1 -------------------------------------------------
        UTXO burnSource = null;
        for (UTXO u : utxos(l1Url, key, true)) {
            if (u.getValue().getValue().equals(AMOUNT)
                    && !l1OutpointsBeforeMint.contains(outpointKey(u))) {
                burnSource = u;
                break;
            }
        }
        assertNotNull(burnSource,
                "no confirmed wrapped bc UTXO of " + AMOUNT + " sat minted by this drill on L1");
        String l0Recipient = Address.fromHash160(networkParameters, key.getPubKeyHash()).toBase58();
        String tokenIdHex = BIG_TOKEN_HEX;
        long burnFee = Long.getLong("bridge.drill.feeSat",
                networkParameters.getDefaultFee());
        BigInteger feeAmount = BigInteger.valueOf(burnFee);
        UTXO feeSource = null;
        if (burnFee > 0) {
            // C2: a native BIG burn destroys AMOUNT and must PAY the chain fee
            // on top of it; spend a separate confirmed output for the fee.
            for (UTXO u : utxos(l1Url, key, true)) {
                if (outpointKey(u).equals(outpointKey(burnSource))) {
                    continue;
                }
                if (u.getValue().getValue().compareTo(feeAmount) >= 0) {
                    feeSource = u;
                    break;
                }
            }
            assertNotNull(feeSource,
                    "no separate confirmed L1 UTXO of " + feeAmount + " sat to pay the burn fee");
        }
        Transaction burnTx = new Transaction(networkParameters);
        burnTx.setVersion(PQConstants.TX_PQ_VERSION);
        burnTx.setToAddressInSubtangle(key.getPubKeyHash());
        burnTx.setDataClassName(BridgeBurnInfo.DATA_CLASS);
        burnTx.setData(new BridgeBurnInfo(CHAIN_ID, vaultRef, l0Recipient,
                AMOUNT.longValueExact(), tokenIdHex).toBytes());
        List<UTXO> burnInputs = new ArrayList<>();
        burnInputs.add(burnSource);
        if (feeSource != null) {
            burnInputs.add(feeSource);
        }
        for (UTXO sourceUtxo : burnInputs) {
            FreeStandingTransactionOutput connected =
                    new FreeStandingTransactionOutput(networkParameters, sourceUtxo);
            burnTx.addInput(sourceUtxo.getBlockHash(), connected);
            burnTx.getInputs().get(burnTx.getInputs().size() - 1)
                    .getOutpoint().connectedOutput = connected;
        }
        if (feeSource != null) {
            BigInteger change = feeSource.getValue().getValue().subtract(feeAmount);
            if (change.signum() > 0) {
                burnTx.addOutput(new net.bigtai.core.Coin(change,
                        NetworkParameters.BIGT_AI_TOKENID),
                        Address.fromHash160(networkParameters, key.getPubKeyHash()));
            }
        }
        for (int i = 0; i < burnInputs.size(); i++) {
            UTXO sourceUtxo = burnInputs.get(i);
            Sha256Hash burnSighash = burnTx.hashForSignature(i,
                    sourceUtxo.getScript().getProgram(), Transaction.SigHash.ALL, false);
            burnTx.getInputs().get(i).setScriptSig(
                    ScriptBuilder.createInputScriptForPQ(key.sign(burnSighash), key));
        }
        // --- 4b) C2: hostile L1 self-anchor for this burn -------------------
        // An attacker can post a fee-free L1 CROSSTANGLE self-anchor whose
        // certificate chain starts at a checkpoint L0 has not trusted yet (the
        // anchor epoch itself). L1 accepts it because it describes L1's own
        // chain. Freeze L0 before the burn is submitted so the honest anchor
        // producer cannot race us to L0 while L1 finalizes the burn and the
        // hostile anchor is installed; after the attack is confirmed, resume
        // L0 and require a different, valid anchor to reach L0 and the burn to
        // release exactly once.
        BridgeLightClientState l0OfL1BeforeAttack = bridgeState(contextRoot, CHAIN_ID);
        List<ProcessHandle> l0Processes = serverProcesses(contextRoot);
        assertFalse(l0Processes.isEmpty(), "no L0 server JVM found to pause for the C2 attack");
        log.info("C2 attack: pausing L0 ({} process(es)) before burn from checkpoint epoch {}",
                l0Processes.size(), l0OfL1BeforeAttack.getEpoch());
        boolean l0Paused = false;
        LayerAnchor hostileAnchor = null;
        Block hostileAnchorBlock = null;
        String burnTxId = burnTx.getHashAsString();
        try {
            pause(l0Processes, true);
            l0Paused = true;
            l1Wallet.submitTransaction(burnTx);
            log.info("burn submitted on L1: txid={} amount={} fee={} vaultRef={} recipient={}",
                    burnTxId, AMOUNT, feeAmount, vaultRef, l0Recipient);
            Map<?, ?> burnStatus = waitForTxStatus(l1Url, burnTxId, "CONFIRMED", BURN_TIMEOUT_SEC);
            assertEquals("CONFIRMED", String.valueOf(burnStatus.get("status")),
                    "burn transaction did not confirm on L1: " + burnStatus);
            Object burnBlockHashRaw = burnStatus.get("blockHash");
            assertNotNull(burnBlockHashRaw,
                    "confirmed burn transaction has no blockHash: " + burnStatus);
            String burnBlockHash = burnBlockHashRaw.toString();
            log.info("burn confirmed on L1: txid={} block={}", burnTxId, burnBlockHash);
            BigInteger l1AfterBurn = confirmedBig(l1Url, key);
            BigInteger expectedAfterBurn = l1AfterMint.subtract(AMOUNT).subtract(feeAmount);
            log.info("L1 balance after burn: {} (expected {})", l1AfterBurn, expectedAfterBurn);
            assertEquals(expectedAfterBurn, l1AfterBurn,
                    "L1 wrapped bc must decrease by exactly AMOUNT + the explicit fee");

            BridgeProofBundle burnBundle = waitForBurnProofOnL1(burnBlockHash,
                    l0OfL1BeforeAttack, RELEASE_TIMEOUT_SEC);
            long anchorEpoch = burnBundle.getCheckpointEpoch();
            assertTrue(anchorEpoch > l0OfL1BeforeAttack.getEpoch(),
                    "C2: hostile anchor chain must start above L0's trusted epoch "
                            + l0OfL1BeforeAttack.getEpoch() + " (got " + anchorEpoch + ")");
            BridgeProofBundle headBundle = requestL1BridgeProof(l0OfL1BeforeAttack,
                    anchorEpoch, burnBundle.getCheckpointHash().toString());
            assertEquals(burnBundle.getCheckpointHash(), headBundle.getCheckpointHash(),
                    "head proof checkpoint does not match the burn proof checkpoint");
            assertEquals(burnBundle.getConfirmedRoot(), headBundle.getConfirmedRoot(),
                    "head proof root does not match the burn proof root");

            List<BridgeCheckpointCertificate> certs = burnBundle.getCertificates();
            assertFalse(certs == null || certs.isEmpty(),
                    "L1 proof bundle has no certificate chain");
            BridgeCheckpointCertificate finalityLink = certs.get(certs.size() - 1);
            assertEquals(anchorEpoch, finalityLink.getPreviousEpoch(),
                    "proof bundle does not end with a finality link from the anchor epoch");
            assertEquals(anchorEpoch + 1, finalityLink.getEpoch(),
                    "proof bundle finality link does not advance one epoch");
            assertEquals(burnBundle.getCheckpointHash(),
                    finalityLink.getPreviousCheckpointHash(),
                    "proof bundle finality link does not start at the checkpoint head");

            long anchorHeight = Math.multiplyExact(anchorEpoch,
                    networkParameters.getSlotsPerEpoch());
            hostileAnchor = new LayerAnchor(CHAIN_ID, CHAIN_ID + ":" + anchorHeight,
                    burnBundle.getCheckpointHash(), anchorHeight,
                    burnBundle.getConfirmedRoot(), null, headBundle.getBlockProof(), null);
            hostileAnchor.setCheckpointEpoch(anchorEpoch);
            hostileAnchor.setCertificates(List.of(finalityLink));
            hostileAnchor.setBurns(List.of(new LayerAnchor.AnchorBurn(
                    vaultRef, l0Recipient, AMOUNT.longValueExact(), tokenIdHex)));
            hostileAnchor.setBurnProofs(List.of(new BridgeBlockProof(
                    burnBundle.getBlockBytes(), burnBundle.getTransactionIndex(),
                    burnBundle.getTransactionProof(), burnBundle.getBlockProof())));
            hostileAnchorBlock = submitL1SelfAnchor(hostileAnchor, ANCHOR_TIMEOUT_SEC);
            log.info("C2 attack: hostile L1 self-anchor confirmed: tx={} block={} epoch={} "
                            + "certs={} burn={}",
                    hostileAnchorBlock.getTransactions().get(0).getHash(),
                    hostileAnchorBlock.getHash(), anchorEpoch,
                    hostileAnchor.getCertificates().size(), vaultRef);
        } finally {
            if (l0Paused) {
                pause(l0Processes, false);
                log.info("C2 attack: L0 resumed");
            }
        }
        assertNotNull(hostileAnchor, "C2: hostile L1 self-anchor was not built");
        assertNotNull(hostileAnchorBlock, "C2: hostile L1 self-anchor was not confirmed on L1");

        // --- 5) Anchor to L0 + 6) release on L0 -----------------------------
        AnchorRecord anchor = waitForBurnAnchor(CHAIN_ID, vaultRef, RELEASE_TIMEOUT_SEC);
        log.info("anchor confirmed on L0: block={} l1Height={} burnJson={}",
                anchor.getBlockHash(), anchor.getL1Height(), anchor.getBurnJson());
        LayerAnchor acceptedAnchor = anchorInBlock(contextRoot,
                anchor.getBlockHash().toString());
        assertFalse(Arrays.equals(acceptedAnchor.toByteArray(), hostileAnchor.toByteArray()),
                "C2: L0 accepted the hostile L1 self-anchor instead of a different valid anchor");
        List<BridgeCheckpointCertificate> acceptedCerts = acceptedAnchor.getCertificates();
        assertFalse(acceptedCerts == null || acceptedCerts.isEmpty(),
                "C2: the valid anchor accepted by L0 must carry a certificate chain");
        BridgeCheckpointCertificate acceptedFirst = acceptedCerts.get(0);
        boolean hasAnchorFinalityLink = false;
        for (BridgeCheckpointCertificate cert : acceptedCerts) {
            if (cert.getPreviousEpoch() == acceptedAnchor.getCheckpointEpoch()
                    && cert.getEpoch() == acceptedAnchor.getCheckpointEpoch() + 1
                    && cert.getPreviousCheckpointHash()
                            .equals(acceptedAnchor.getL1RewardHeadHash())) {
                hasAnchorFinalityLink = true;
                break;
            }
        }
        assertTrue(hasAnchorFinalityLink,
                "C2: valid anchor certificate chain must include the finality link for "
                        + "checkpoint " + acceptedAnchor.getCheckpointEpoch());
        boolean acceptedStartsAtTrustedCheckpoint = false;
        for (BridgeLightClientState trusted : bridgeStates(contextRoot, CHAIN_ID)) {
            if (trusted.getEpoch() == acceptedFirst.getPreviousEpoch()
                    && trusted.getCheckpointHash().equals(acceptedFirst.getPreviousCheckpointHash())) {
                acceptedStartsAtTrustedCheckpoint = true;
                break;
            }
        }
        assertTrue(acceptedStartsAtTrustedCheckpoint,
                "C2: valid anchor chain must start at a checkpoint L0 already trusts "
                        + "(epoch " + acceptedFirst.getPreviousEpoch() + ", checkpoint "
                        + acceptedFirst.getPreviousCheckpointHash() + ")");
        assertEquals(1, confirmedBurnAnchorCount(CHAIN_ID, vaultRef),
                "C2: exactly one confirmed anchor may carry this burn");
        BigInteger l0After = verifyRelease(key, l0Before, vaultAddress, vaultRef,
                l0ChainLengthBeforeLock);
        BridgeLightClientState l0OfL1After = bridgeState(contextRoot, CHAIN_ID);
        log.info("L0 light-client({}) epoch {} -> {} (anchor height {})", CHAIN_ID,
                l0OfL1.getEpoch(), l0OfL1After.getEpoch(), anchor.getL1Height());
        verifyWrappedSupplyMatchesVault(vaultAddress, supplyBaseline, feeAmount);

        log.info("BRIDGE DRILL OK: lock={} -> gap {}s (epoch {} -> {}) -> mint {} -> burn {} "
                        + "-> hostile self-anchor {} rejected -> anchor {} -> release (L0 {} -> {})",
                lockTxId, pausedSeconds, stateEpochBeforePause, finalizedDuringPause,
                l1AfterMint, burnTxId, hostileAnchorBlock.getHash(),
                anchor.getBlockHash(), l0Before, l0After);
    }

    /**
     * Resume leg (opt-in): verify the anchor and release of an already
     * confirmed burn without repeating lock, mint and burn. A full round trip
     * waits on several finality epochs, so after a failure in the anchor leg
     * this re-checks the remaining legs of the same burn.
     *
     * <pre>
     *   -Dbridge.drill.resumeVaultRef=&lt;vaultRef&gt;
     * </pre>
     */
    @Test
    @EnabledIfSystemProperty(named = "bridge.drill.resumeVaultRef", matches = "\\S+")
    public void testResumeAnchorAndRelease() throws Exception {
        PQKey key = wallet.walletKeys(null).get(0);
        String vaultRef = System.getProperty("bridge.drill.resumeVaultRef");
        BigInteger l0Before = confirmedBig(contextRoot, key);
        BridgeLightClientState l0OfL1 = bridgeState(contextRoot, CHAIN_ID);
        log.info("resume: vaultRef={} L0 balance={} L0 light-client({}) epoch={}",
                vaultRef, l0Before, CHAIN_ID, l0OfL1.getEpoch());
        Map<?, ?> info = json(post(contextRoot + ReqCmd.getBridgeInfo.name(), Map.of()));
        Object vaultAddressRaw = info.get("vaultAddress");
        assertTrue(vaultAddressRaw != null && !vaultAddressRaw.toString().isBlank(),
                "no vaultAddress in bridge info: " + info);
        String vaultAddress = vaultAddressRaw.toString();
        AnchorRecord anchor = waitForBurnAnchor(CHAIN_ID, vaultRef, RELEASE_TIMEOUT_SEC);
        log.info("resume: anchor confirmed on L0: block={} l1Height={} burnJson={}",
                anchor.getBlockHash(), anchor.getL1Height(), anchor.getBurnJson());
        BigInteger l0After = verifyRelease(key, l0Before.add(AMOUNT), vaultAddress, vaultRef,
                0L);
        BridgeLightClientState l0OfL1After = bridgeState(contextRoot, CHAIN_ID);
        log.info("resume: L0 light-client({}) epoch {} -> {} (anchor height {})", CHAIN_ID,
                l0OfL1.getEpoch(), l0OfL1After.getEpoch(), anchor.getL1Height());
        log.info("BRIDGE DRILL RESUME OK: vaultRef={} anchor={} release (L0 {} -> {})",
                vaultRef, anchor.getBlockHash(), l0Before, l0After);
    }

    /**
     * The released amount must confirm back at the wallet key on L0 exactly
     * once: after the balance target is reached, wait for further L0 finality
     * and recheck the balance, the vault collateral and the number of confirmed
     * {@code VaultReleaseInfo} transactions for this vaultRef.
     */
    private BigInteger verifyRelease(PQKey key, BigInteger expectedAtLeast, String vaultAddress,
            String vaultRef, long scanFromChainLength) throws Exception {
        BigInteger l0After = waitForBig(contextRoot, key, expectedAtLeast, RELEASE_TIMEOUT_SEC,
                "L0 release");
        log.info("L0 balance after release: {} (expected >= {})", l0After, expectedAtLeast);
        assertTrue(l0After.compareTo(expectedAtLeast) >= 0,
                "L0 release did not restore the locked amount: " + l0After + " < " + expectedAtLeast);
        assertTrue(l0After.compareTo(expectedAtLeast.add(AMOUNT)) < 0,
                "C2: the burn was released more than once on L0: " + l0After
                        + " >= " + expectedAtLeast + " + " + AMOUNT);
        String vaultHash160 = Utils.HEX.encode(
                Address.fromBase58(networkParameters, vaultAddress).getHash160());
        BigInteger collateralAfter = confirmedTokenBalance(contextRoot, vaultHash160);
        int releasesAfter = confirmedReleaseCount(vaultRef, scanFromChainLength,
                chainLength(contextRoot));
        assertEquals(1, releasesAfter,
                "C2: expected exactly one confirmed release for vaultRef " + vaultRef
                        + " on L0, got " + releasesAfter);
        long releaseFinalized = finalizedEpoch(contextRoot);
        long stableFinalized = waitForFinalizedEpoch(contextRoot, releaseFinalized + 2);
        BigInteger l0Stable = confirmedBig(contextRoot, key);
        assertTrue(l0Stable.compareTo(expectedAtLeast) >= 0,
                "C2: L0 balance fell after further finality (epoch " + stableFinalized
                        + "): " + l0Stable + " < " + expectedAtLeast);
        assertTrue(l0Stable.compareTo(expectedAtLeast.add(AMOUNT)) < 0,
                "C2: L0 balance gained a duplicate release after further finality (epoch "
                        + stableFinalized + "): " + l0Stable + " >= " + expectedAtLeast
                        + " + " + AMOUNT);
        BigInteger collateralStable = confirmedTokenBalance(contextRoot, vaultHash160);
        assertEquals(collateralAfter, collateralStable,
                "C2: vault collateral changed after further finality (epoch " + stableFinalized
                        + "): a duplicate release was confirmed");
        int releasesStable = confirmedReleaseCount(vaultRef, scanFromChainLength,
                chainLength(contextRoot));
        assertEquals(1, releasesStable,
                "C2: expected exactly one confirmed release for vaultRef " + vaultRef
                        + " after further finality, got " + releasesStable);
        log.info("L0 release stable after finalized epoch {}: balance={} vaultCollateral={} "
                        + "confirmedReleases={}",
                stableFinalized, l0Stable, collateralStable, releasesStable);
        return l0After;
    }

    // ---------------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------------

    private byte[] post(String url, Object body) throws Exception {
        byte[] payload = body instanceof byte[] bytes ? bytes : Json.jsonmapper().writeValueAsBytes(body);
        return OkHttp3Util.post(url, payload);
    }

    private Map<?, ?> json(byte[] raw) throws Exception {
        return Json.jsonmapper().readValue(raw, Map.class);
    }

    private BridgeLightClientState bridgeState(String baseUrl, String sourceChainId) throws Exception {
        byte[] raw = post(baseUrl + ReqCmd.getBridgeState.name(), Map.of("sourceChainId", sourceChainId));
        Map<?, ?> resp = json(raw);
        Object hex = resp.get("dataHex");
        if (hex == null) {
            throw new IllegalStateException("no bridge state from " + baseUrl + " for " + sourceChainId
                    + ": " + new String(raw, StandardCharsets.UTF_8));
        }
        return BridgeLightClientStore.decode(Utils.HEX.decode(hex.toString()));
    }

    private List<BridgeLightClientState> bridgeStates(String baseUrl, String sourceChainId)
            throws Exception {
        byte[] raw = post(baseUrl + ReqCmd.getBridgeStates.name(),
                Map.of("sourceChainId", sourceChainId));
        Map<?, ?> resp = json(raw);
        Object hex = resp.get("dataHex");
        if (hex == null) {
            throw new IllegalStateException("no bridge state list from " + baseUrl + " for "
                    + sourceChainId + ": " + new String(raw, StandardCharsets.UTF_8));
        }
        return BridgeLightClientStore.decodeStateList(Utils.HEX.decode(hex.toString()));
    }

    private long finalizedEpoch(String baseUrl) throws Exception {
        return BridgeDrillChainInfo.fetch(baseUrl).finalizedEpoch();
    }

    private long chainLength(String baseUrl) throws Exception {
        return BridgeDrillChainInfo.fetch(baseUrl).confirmedChainLength();
    }

    private long waitForFinalizedEpoch(String baseUrl, long targetEpoch) throws Exception {
        long last = 0;
        for (int i = 0; i < RELEASE_TIMEOUT_SEC; i += 3) {
            last = finalizedEpoch(baseUrl);
            if (last >= targetEpoch) {
                return last;
            }
            if (i > 0 && i % 30 == 0) {
                log.info("still waiting for finalized epoch {} at {}: {} ({}s)",
                        targetEpoch, baseUrl, last, i);
            }
            Thread.sleep(3000);
        }
        throw new IllegalStateException("finalized epoch at " + baseUrl
                + " did not reach " + targetEpoch + " after " + RELEASE_TIMEOUT_SEC
                + "s (last " + last + ")");
    }

    private List<UTXO> utxos(String baseUrl, PQKey key, boolean confirmedOnly) throws Exception {
        return utxosByHash160(baseUrl, Utils.HEX.encode(key.getPubKeyHash()), confirmedOnly);
    }

    private List<UTXO> utxosByHash160(String baseUrl, String hash160Hex, boolean confirmedOnly) throws Exception {
        byte[] raw = post(baseUrl + ReqCmd.getBalances.name(), List.of(hash160Hex));
        GetBalancesResponse r = Json.jsonmapper().readValue(raw, GetBalancesResponse.class);
        List<UTXO> out = new ArrayList<>();
        if (r != null && r.getOutputs() != null) {
            for (UTXO u : r.getOutputs()) {
                if (u == null || u.getValue() == null || u.isSpent()) {
                    continue;
                }
                if (!Arrays.equals(NetworkParameters.BIGT_AI_TOKENID, u.getValue().getTokenid())) {
                    continue;
                }
                if (u.getValue().getValue().signum() <= 0) {
                    continue;
                }
                if (confirmedOnly && !u.isConfirmed()) {
                    continue;
                }
                out.add(u);
            }
        }
        return out;
    }

    private BigInteger confirmedBig(String baseUrl, PQKey key) throws Exception {
        BigInteger sum = BigInteger.ZERO;
        for (UTXO u : utxos(baseUrl, key, true)) {
            sum = sum.add(u.getValue().getValue());
        }
        return sum;
    }

    private BigInteger waitForBig(String baseUrl, PQKey key, BigInteger atLeast, int timeoutSec, String what)
            throws Exception {
        BigInteger last = BigInteger.ZERO;
        for (int i = 0; i < timeoutSec; i += 2) {
            last = confirmedBig(baseUrl, key);
            if (last.compareTo(atLeast) >= 0) {
                return last;
            }
            if (i > 0 && i % 30 == 0) {
                log.info("still waiting for {}: {} / {} ({}s)", what, last, atLeast, i);
            }
            Thread.sleep(2000);
        }
        return last;
    }

    private static String outpointKey(UTXO u) {
        return u.getBlockHash().toString() + ":" + u.getIndex();
    }

    /**
     * C2: every wrapped coin on L1 must always be backed by collateral still
     * locked in the L0 vault ({@code supply <= collateral}), and the settled
     * gap {@code vault - supply} may grow by no more than the L1 fees paid by
     * the drill. A burn removes the wrapped amount and the fee from L1 supply;
     * the fee is returned to validators only if the rewarded epoch has an
     * eligible voter. An epoch with no eligible voter pays nothing and marks
     * its referenced blocks rewarded, so that fee is never returned and the
     * gap legitimately stays larger by up to the paid fee.
     */
    private void verifyWrappedSupplyMatchesVault(String vaultAddress,
            BridgeSupplyInvariant.Baseline baseline, BigInteger knownFeesPaid)
            throws Exception {
        String vaultHash160 = Utils.HEX.encode(
                Address.fromBase58(networkParameters, vaultAddress).getHash160());
        BigInteger supply;
        BigInteger locked;
        long deadline = System.currentTimeMillis() + 120_000L;
        while (true) {
            supply = openTokenSupply(l1Url, BIG_TOKEN_HEX);
            locked = confirmedTokenBalance(contextRoot, vaultHash160);
            BridgeSupplyInvariant.assertBacked(locked, supply,
                    "C2 post-release supply check");
            BridgeSupplyInvariant.assertGapNotShrunk(baseline.gap(), locked, supply,
                    "C2 post-release supply check");
            if (BridgeSupplyInvariant.withinTolerance(baseline.gap(), locked, supply,
                    knownFeesPaid)) {
                break;
            }
            if (System.currentTimeMillis() >= deadline) {
                break;
            }
            Thread.sleep(2000);
        }
        BridgeSupplyInvariant.verifyFinal(baseline.vault(), baseline.supply(),
                locked, supply, knownFeesPaid);
        long matchedFinalized = finalizedEpoch(contextRoot);
        long stableFinalized = waitForFinalizedEpoch(contextRoot, matchedFinalized + 2);
        BigInteger supplyAfter = openTokenSupply(l1Url, BIG_TOKEN_HEX);
        BigInteger lockedAfter = confirmedTokenBalance(contextRoot, vaultHash160);
        BridgeSupplyInvariant.verifyFinal(baseline.vault(), baseline.supply(),
                lockedAfter, supplyAfter, knownFeesPaid);
        log.info("C2 supply check stable after finalized epoch {}: wrapped L1 supply {} <= "
                        + "L0 vault collateral {} (gap {}, settled baseline gap {}, "
                        + "L1 fees paid {})",
                stableFinalized, supplyAfter, lockedAfter,
                lockedAfter.subtract(supplyAfter), baseline.gap(), knownFeesPaid);
    }

    /**
     * Records the settled pre-lock {@code vault - supply} gap. L1 fees are
     * paid only by epoch-start beacons, and a missed epoch-start beacon defers
     * earlier fees to a later one. The baseline is therefore accepted only
     * after several L1 finalized epochs with unchanged vault collateral and
     * wrapped supply and at least one confirmed epoch-start beacon after the
     * baseline reading. A delayed payout that changes the reading replaces the
     * baseline and restarts the wall-clock stability window.
     */
    private BridgeSupplyInvariant.Baseline measureSupplyBaseline(String vaultAddress)
            throws Exception {
        String vaultHash160 = Utils.HEX.encode(
                Address.fromBase58(networkParameters, vaultAddress).getHash160());
        BridgeDrillChainInfo.Snapshot l0Baseline = BridgeDrillChainInfo.fetch(contextRoot);
        BridgeDrillChainInfo.Snapshot l1Baseline = BridgeDrillChainInfo.fetch(l1Url);
        BigInteger vault = confirmedTokenBalance(contextRoot, vaultHash160);
        BigInteger supply = openTokenSupply(l1Url, BIG_TOKEN_HEX);
        BridgeBaselineSettler settler = new BridgeBaselineSettler(vault, supply,
                l0Baseline.finalizedEpoch(), l1Baseline.finalizedEpoch(),
                l1Baseline.confirmedChainLength(), BASELINE_STABLE_EPOCHS);
        long deadline = System.currentTimeMillis() + BASELINE_TIMEOUT_SEC * 1000L;
        while (!settler.settled()) {
            if (System.currentTimeMillis() >= deadline) {
                throw new IllegalStateException("L0 vault collateral and wrapped L1 supply "
                        + "did not settle before the lock within " + BASELINE_TIMEOUT_SEC
                        + "s: " + settler.describe());
            }
            long targetL0Epoch = settler.lastL0Epoch() + 1;
            long targetL1Epoch = settler.lastL1Epoch() + 1;
            waitForFinalizedEpoch(contextRoot, targetL0Epoch);
            waitForFinalizedEpoch(l1Url, targetL1Epoch);
            BridgeDrillChainInfo.Snapshot l0Next = BridgeDrillChainInfo.fetch(contextRoot);
            BridgeDrillChainInfo.Snapshot l1Next = BridgeDrillChainInfo.fetch(l1Url);
            scanConfirmedEpochStartBeacons(settler, l1Next.confirmedChainLength());
            BigInteger nextVault = confirmedTokenBalance(contextRoot, vaultHash160);
            BigInteger nextSupply = openTokenSupply(l1Url, BIG_TOKEN_HEX);
            if (settler.observe(l0Next.finalizedEpoch(), l1Next.finalizedEpoch(),
                    nextVault, nextSupply, l1Next.confirmedChainLength())) {
                log.info("bridge supply baseline settled: {}",
                        settler.describe());
                return settler.baseline();
            }
            log.info("bridge supply baseline still settling: {}", settler.describe());
        }
        return settler.baseline();
    }

    /**
     * Scans confirmed L1 epoch-start beacons after the current settled
     * baseline chainlength and records the newest one.
     */
    private void scanConfirmedEpochStartBeacons(BridgeBaselineSettler settler,
            long upToChainLength) throws Exception {
        long after = settler.baselineL1ChainLength();
        if (upToChainLength <= after) {
            return;
        }
        long epochStart = L1EpochStartScan.latestConfirmedEpochStartAfter(after,
                upToChainLength, networkParameters.getSlotsPerEpoch(),
                this::fetchL1RewardPage, this::fetchL1Blocks);
        if (epochStart >= 0) {
            settler.markEpochStartBeacon(epochStart);
        }
    }

    private GetTXRewardListResponse fetchL1RewardPage(int offset, int count)
            throws Exception {
        Map<String, Object> request = new HashMap<>();
        request.put("offset", offset);
        request.put("count", count);
        byte[] raw = post(l1Url + ReqCmd.getAllConfirmedReward.name(), request);
        GetTXRewardListResponse response =
                Json.jsonmapper().readValue(raw, GetTXRewardListResponse.class);
        if (response == null) {
            throw new IllegalStateException("L1 getAllConfirmedReward returned no response");
        }
        return response;
    }

    private List<Block> fetchL1Blocks(List<String> blockHashes) throws Exception {
        Map<String, Object> request = new HashMap<>();
        request.put("hashHexs", blockHashes);
        byte[] raw = post(l1Url + ReqCmd.getBlocksByHashList.name(), request);
        GetBlockListResponse response =
                Json.jsonmapper().readValue(raw, GetBlockListResponse.class);
        List<Block> blocks = new ArrayList<>();
        if (response == null || response.getBlockbytelist() == null) {
            return blocks;
        }
        for (byte[] blockBytes : response.getBlockbytelist()) {
            if (blockBytes != null) {
                blocks.add(networkParameters.getDefaultSerializer().makeBlock(blockBytes));
            }
        }
        return blocks;
    }

    /**
     * Counts distinct containing blocks with a server-reported confirmed
     * VaultReleaseInfo transaction naming {@code vaultRef} in the canonical
     * chain across the chainlength window. Confirmation is read from
     * {@code searchBlockByBlockHashs} because {@code blocksFromChainLength}
     * returns every block in the height window, including unconfirmed or
     * orphaned ones, and two blocks carrying the same deterministic release
     * transaction must still count as two.
     */
    private int confirmedReleaseCount(String vaultRef, long fromChainLength,
            long toChainLength) throws Exception {
        long from = Math.max(0L, Math.min(fromChainLength, toChainLength));
        long to = Math.max(from, toChainLength);
        Set<String> releaseBlocks = new HashSet<>();
        for (long chunkStart = from; chunkStart <= to; chunkStart += 2000L) {
            long chunkEnd = Math.min(to, chunkStart + 1999L);
            long afterHeight = -1L;
            String afterHash = "";
            while (true) {
                Map<String, Object> request = new HashMap<>();
                request.put("start", Long.toString(chunkStart));
                request.put("end", Long.toString(chunkEnd));
                request.put("afterHeight", Long.toString(afterHeight));
                request.put("afterHash", afterHash);
                request.put("limit", "2000");
                byte[] raw = post(contextRoot + ReqCmd.blocksFromChainLength.name(), request);
                GetBlockListResponse page = Json.jsonmapper().readValue(raw,
                        GetBlockListResponse.class);
                List<byte[]> blocks = page == null ? null : page.getBlockbytelist();
                if (blocks == null || blocks.isEmpty()) {
                    break;
                }
                Block last = null;
                for (byte[] blockBytes : blocks) {
                    Block block = networkParameters.getDefaultSerializer().makeBlock(blockBytes);
                    last = block;
                    if (block.getTransactions() == null) {
                        continue;
                    }
                    for (Transaction tx : block.getTransactions()) {
                        if (tx == null || tx.getData() == null
                                || !VaultReleaseInfo.DATA_CLASS.equals(tx.getDataClassName())) {
                            continue;
                        }
                        VaultReleaseInfo info = VaultReleaseInfo.fromBytes(tx.getData());
                        if (vaultRef.equals(info.getVaultRef())) {
                            releaseBlocks.add(block.getHash().toString());
                        }
                    }
                }
                if (last == null) {
                    break;
                }
                long nextHeight = last.getHeight();
                String nextHash = Utils.HEX.encode(last.getHash().getBytes());
                if (nextHeight == afterHeight && nextHash.equals(afterHash)) {
                    break;
                }
                afterHeight = nextHeight;
                afterHash = nextHash;
            }
        }
        if (releaseBlocks.isEmpty()) {
            return 0;
        }
        Map<String, Object> request = new HashMap<>();
        request.put("blockhashs", new ArrayList<>(releaseBlocks));
        byte[] raw = post(contextRoot + ReqCmd.searchBlockByBlockHashs.name(), request);
        GetBlockEvaluationsResponse response = Json.jsonmapper().readValue(raw,
                GetBlockEvaluationsResponse.class);
        Set<String> confirmedBlocks = new HashSet<>();
        if (response != null && response.getEvaluations() != null) {
            for (BlockEvaluationDisplay evaluation : response.getEvaluations()) {
                if (evaluation != null && evaluation.isConfirmed()
                        && evaluation.getBlockHash() != null) {
                    String hash = evaluation.getBlockHash().toString();
                    if (releaseBlocks.contains(hash)) {
                        confirmedBlocks.add(hash);
                    }
                }
            }
        }
        return confirmedBlocks.size();
    }

    private BigInteger confirmedTokenBalance(String baseUrl, String hash160Hex) throws Exception {
        BigInteger sum = BigInteger.ZERO;
        for (UTXO u : utxosByHash160(baseUrl, hash160Hex, true)) {
            sum = sum.add(u.getValue().getValue());
        }
        return sum;
    }

    private BigInteger openTokenSupply(String baseUrl, String tokenIdHex) throws Exception {
        BigInteger total = BigInteger.ZERO;
        long offset = 0L;
        for (int pageCount = 0; pageCount < 10_000; pageCount++) {
            Map<String, Object> request = new HashMap<>();
            request.put("tokenid", tokenIdHex);
            request.put("offset", offset);
            request.put("count", 2000);
            byte[] raw = post(baseUrl + ReqCmd.outputsOfTokenid.name(), request);
            GetOutputsResponse page = Json.jsonmapper().readValue(raw, GetOutputsResponse.class);
            if (page != null && page.getOutputs() != null) {
                for (UTXO u : page.getOutputs()) {
                    if (u == null || u.getValue() == null || u.isSpent()) {
                        continue;
                    }
                    if (!Arrays.equals(NetworkParameters.BIGT_AI_TOKENID,
                            u.getValue().getTokenid())) {
                        continue;
                    }
                    total = total.add(u.getValue().getValue());
                }
            }
            Long next = page == null ? null : page.getNextOffset();
            boolean hasMore = page != null && Boolean.TRUE.equals(page.getHasMore());
            if (!hasMore || next == null || next <= offset) {
                break;
            }
            offset = next;
        }
        return total;
    }

    private String waitForVaultOutpoint(String vaultAddress, String txId, int timeoutSec) throws Exception {
        String hash160Hex = Utils.HEX.encode(
                Address.fromBase58(networkParameters, vaultAddress).getHash160());
        for (int i = 0; i < timeoutSec; i += 2) {
            for (UTXO u : utxosByHash160(contextRoot, hash160Hex, false)) {
                if (u.getTxHash().toString().equals(txId)) {
                    return u.getBlockHash().toString() + ":" + u.getIndex();
                }
            }
            Thread.sleep(2000);
        }
        throw new IllegalStateException("vault outpoint for lock tx " + txId + " not found");
    }

    private boolean isVaultOutpointConfirmed(String vaultAddress, String txId) throws Exception {
        String hash160Hex = Utils.HEX.encode(
                Address.fromBase58(networkParameters, vaultAddress).getHash160());
        for (UTXO u : utxosByHash160(contextRoot, hash160Hex, true)) {
            if (u.getTxHash().toString().equals(txId)) {
                return true;
            }
        }
        return false;
    }

    private Map<?, ?> waitForTxStatus(String baseUrl, String txHash, String expected,
            int timeoutSec)
            throws Exception {
        String last = "UNKNOWN";
        Map<?, ?> status = null;
        for (int i = 0; i < timeoutSec; i += 2) {
            Map<String, String> request = new HashMap<>();
            request.put("txHash", txHash);
            status = json(OkHttp3Util.postString(
                    baseUrl + ReqCmd.getTransactionStatus.name(),
                    Json.jsonmapper().writeValueAsString(request)));
            Object s = status.get("status");
            last = s == null ? "UNKNOWN" : s.toString();
            if (expected.equals(last)) {
                return status;
            }
            if ("DROPPED".equals(last)) {
                return status;
            }
            if (i > 0 && i % 60 == 0) {
                log.info("still waiting for {} {}: {} ({}s)", txHash, expected, last, i);
            }
            Thread.sleep(2000);
        }
        return status;
    }

    private BridgeProofBundle requestL1BridgeProof(BridgeLightClientState from, long targetEpoch,
            String blockHash, int txIndex) throws Exception {
        Map<String, Object> request = new HashMap<>();
        request.put("fromEpoch", from.getEpoch());
        request.put("fromCheckpoint", from.getCheckpointHash().toString());
        request.put("targetEpoch", targetEpoch < 0 ? "latest" : targetEpoch);
        request.put("lockBlockHash", blockHash);
        request.put("txIndex", txIndex);
        // Keep the exact same request (target epoch included) across 429
        // retries: the endpoint is read-only and only rejects because the
        // previous proof call is still inside its 250 ms throttle window.
        return BridgeProofRetry.on429(() -> fetchL1BridgeProof(request),
                PROOF_RETRY_TIMEOUT_MS, BridgeProofRetry.RETRY_DELAY_MS);
    }

    private BridgeProofBundle fetchL1BridgeProof(Map<String, Object> request) throws Exception {
        Map<?, ?> resp = json(post(l1Url + ReqCmd.getBridgeProof.name(), request));
        Object hex = resp.get("dataHex");
        if (hex == null || hex.toString().isEmpty()) {
            throw new IllegalStateException("L1 getBridgeProof failed: " + resp);
        }
        return BridgeProofBundle.parse(Utils.HEX.decode(hex.toString()));
    }

    private BridgeProofBundle requestL1BridgeProof(BridgeLightClientState from, long targetEpoch,
            String blockHash) throws Exception {
        return requestL1BridgeProof(from, targetEpoch, blockHash, 0);
    }

    private BridgeProofBundle waitForBurnProofOnL1(String burnBlockHash,
            BridgeLightClientState from, int timeoutSec) throws Exception {
        Exception last = null;
        for (int i = 0; i < timeoutSec; i += 2) {
            try {
                return requestL1BridgeProof(from, -1L, burnBlockHash);
            } catch (Exception notYet) {
                last = notYet;
            }
            if (i > 0 && i % 30 == 0) {
                log.info("C2 attack: waiting for L1 finalized root to include burn block {} ({}s): {}",
                        burnBlockHash, i, last.getMessage());
            }
            Thread.sleep(2000);
        }
        throw new IllegalStateException("L1 never finalized a checkpoint including burn block "
                + burnBlockHash + " in " + timeoutSec + "s", last);
    }

    private Block fetchL1TipBlock() throws Exception {
        Map<?, ?> resp = json(post(l1Url + ReqCmd.getTips.name(), Map.of()));
        Object text = resp.get("text");
        if (text == null) {
            throw new IllegalStateException("L1 getTips returned no text: " + resp);
        }
        Map<?, ?> tips = Json.jsonmapper().readValue(text.toString(), Map.class);
        Block block = Block.setBlock7(networkParameters,
                Sha256Hash.wrap(String.valueOf(tips.get("prevBlockHash"))),
                Sha256Hash.wrap(String.valueOf(tips.get("prevBranchBlockHash"))),
                BlockType.BLOCKTYPE_TRANSFER.name(), 0,
                ((Number) tips.get("lastMiningRewardBlock")).longValue());
        block.setHeight(((Number) tips.get("height")).longValue());
        return block;
    }

    private Block submitL1SelfAnchor(LayerAnchor anchor, int timeoutSec) throws Exception {
        Block block = fetchL1TipBlock();
        block.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName("LayerAnchor");
        tx.setData(anchor.toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        String txId = tx.getHashAsString();
        String blockHash = block.getHashAsString();
        Map<?, ?> resp = json(post(l1Url + ReqCmd.batchBlock.name(), block.bitcoinSerialize()));
        Object errorCode = resp.get("errorcode");
        assertTrue(errorCode == null || (errorCode instanceof Number
                        && ((Number) errorCode).intValue() == 0),
                "L1 rejected the hostile self-anchor block: " + resp);
        // A LayerAnchor is a zero-input data-only transaction, so it has no
        // transactionstatus row (TransactionStatusRecord.markBlock skips
        // transactions without inputs). Confirm the block accepted by L1's
        // consensus validation through the block evaluation instead.
        BlockEvaluationDisplay evaluation = waitForL1BlockConfirmed(l1Url, blockHash, timeoutSec);
        assertNotNull(evaluation,
                "hostile L1 self-anchor block did not confirm: block=" + blockHash
                        + " tx=" + txId + " resp=" + resp);
        return block;
    }

    private BlockEvaluationDisplay waitForL1BlockConfirmed(String baseUrl, String blockHash,
            int timeoutSec) throws Exception {
        for (int i = 0; i < timeoutSec; i += 2) {
            Map<String, Object> request = new HashMap<>();
            request.put("blockhashs", List.of(blockHash));
            byte[] raw = post(baseUrl + ReqCmd.searchBlockByBlockHashs.name(), request);
            GetBlockEvaluationsResponse response = Json.jsonmapper().readValue(raw,
                    GetBlockEvaluationsResponse.class);
            if (response != null && response.getEvaluations() != null) {
                for (BlockEvaluationDisplay evaluation : response.getEvaluations()) {
                    if (evaluation != null && evaluation.isConfirmed()
                            && evaluation.getBlockHash() != null
                            && blockHash.equals(evaluation.getBlockHash().toString())) {
                        return evaluation;
                    }
                }
            }
            if (i > 0 && i % 60 == 0) {
                log.info("still waiting for L1 block {} to confirm: UNKNOWN ({}s)",
                        blockHash, i);
            }
            Thread.sleep(2000);
        }
        return null;
    }

    private LayerAnchor anchorInBlock(String baseUrl, String blockHash) throws Exception {
        Map<String, Object> request = new HashMap<>();
        request.put("hashHex", blockHash);
        Map<?, ?> resp = json(post(baseUrl + ReqCmd.getBlockByHash.name(), request));
        Object hex = resp.get("dataHex");
        assertNotNull(hex, "no block data for " + blockHash + ": " + resp);
        Block block = networkParameters.getDefaultSerializer()
                .makeBlock(Utils.HEX.decode(hex.toString()));
        for (Transaction tx : block.getTransactions()) {
            if ("LayerAnchor".equals(tx.getDataClassName()) && tx.getData() != null) {
                return LayerAnchor.parseCanonical(tx.getData());
            }
        }
        throw new IllegalStateException("block " + blockHash + " carries no LayerAnchor");
    }

    /** Every anchor row for the chain, paging past the endpoint's 100-row window. */
    private List<AnchorRecord> fetchAllAnchors(String chainId) throws Exception {
        return AnchorPages.fetchAll(chainId, request -> {
            byte[] raw = post(contextRoot + ReqCmd.getAnchors.name(), request);
            return Json.jsonmapper().readValue(raw,
                    new TypeReference<List<AnchorRecord>>() { });
        });
    }

    private int confirmedBurnAnchorCount(String chainId, String vaultRef) throws Exception {
        int count = 0;
        for (AnchorRecord anchor : fetchAllAnchors(chainId)) {
            String burnJson = anchor.getBurnJson();
            if (anchor.isConfirmed() && burnJson != null && burnJson.contains(vaultRef)) {
                count++;
            }
        }
        return count;
    }

    private AnchorRecord waitForBurnAnchor(String chainId, String vaultRef, int timeoutSec)
            throws Exception {
        for (int i = 0; i < timeoutSec; i += 3) {
            for (AnchorRecord anchor : fetchAllAnchors(chainId)) {
                String burnJson = anchor.getBurnJson();
                if (anchor.isConfirmed() && burnJson != null && burnJson.contains(vaultRef)) {
                    return anchor;
                }
            }
            Thread.sleep(3000);
        }
        throw new IllegalStateException("no confirmed anchor with burn " + vaultRef + " after "
                + timeoutSec + "s");
    }

    /**
     * The L1 order server JVM (the forked Spring Boot process, not maven).
     * Located by the port it listens on: the JVM command line carries the full
     * validator/vault pubkeys and is far too long for ProcessHandle's
     * commandLine(), which truncates and hides the main class. Falls back to
     * pgrep -f on the main class.
     */
    private List<ProcessHandle> l1Processes() throws Exception {
        return serverProcesses(l1Url);
    }

    private List<ProcessHandle> serverProcesses(String baseUrl) throws Exception {
        java.util.Set<Long> pids = new java.util.LinkedHashSet<>();
        int port = java.net.URI.create(baseUrl).getPort();
        if (port > 0) {
            Process ss = new ProcessBuilder("ss", "-tlnp").redirectErrorStream(true).start();
            try (java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(ss.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (!line.contains(":" + port + " ")) {
                        continue;
                    }
                    java.util.regex.Matcher m =
                            java.util.regex.Pattern.compile("pid=(\\d+)").matcher(line);
                    while (m.find()) {
                        pids.add(Long.parseLong(m.group(1)));
                    }
                }
            }
            ss.waitFor();
        }
        if (pids.isEmpty()) {
            String mainClass = baseUrl.equals(l1Url)
                    ? "OrderMatchL1ServerStart" : "Layer0ServerStart";
            Process pgrep = new ProcessBuilder("pgrep", "-f", mainClass)
                    .redirectErrorStream(true).start();
            try (java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(pgrep.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    line = line.trim();
                    if (line.matches("\\d+")) {
                        pids.add(Long.parseLong(line));
                    }
                }
            }
            pgrep.waitFor();
        }
        long self = ProcessHandle.current().pid();
        List<ProcessHandle> out = new ArrayList<>();
        for (long pid : pids) {
            if (pid != self) {
                ProcessHandle.of(pid).ifPresent(out::add);
            }
        }
        return out;
    }

    /** SIGSTOP / SIGCONT the given processes; CONT must be safe to call twice. */
    private void pause(List<ProcessHandle> processes, boolean stop) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("/bin/kill");
        cmd.add(stop ? "-STOP" : "-CONT");
        for (ProcessHandle p : processes) {
            if (p.isAlive()) {
                cmd.add(String.valueOf(p.pid()));
            }
        }
        if (cmd.size() <= 2) {
            return;
        }
        Process kill = new ProcessBuilder(cmd).inheritIO().start();
        int code = kill.waitFor();
        if (code != 0) {
            throw new IllegalStateException("kill " + (stop ? "-STOP" : "-CONT") + " failed: " + cmd);
        }
    }
}
