package net.bigtai.l1.order.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.KeyValue;
import net.bigtai.core.MultiSignAddress;
import net.bigtai.core.MultiSignBy;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SecurityActionInfo;
import net.bigtai.core.SecurityActionType;
import net.bigtai.core.SecurityClaimInfo;
import net.bigtai.core.SecurityClaimType;
import net.bigtai.core.SecurityMerkle;
import net.bigtai.core.SecurityProfile;
import net.bigtai.core.StablecoinPolicy;
import net.bigtai.core.StablecoinPolicyMode;
import net.bigtai.core.Token;
import net.bigtai.core.TokenKeyValues;
import net.bigtai.core.TokenType;
import net.bigtai.core.Transaction;
import net.bigtai.core.TXReward;
import net.bigtai.core.UTXO;
import net.bigtai.core.UserData;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.SignatureBundle;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.response.MultiSignByRequest;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ServiceBase;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

class SecurityHandlerTest {

    private static final class SecurityTestParams extends TestParams {

        SecurityTestParams() {
            this(true);
        }

        SecurityTestParams(boolean hardening) {
            if (hardening) {
                setHardeningChainlength(0L);
            }
        }

        @Override
        public java.util.EnumSet<BlockType> getAllowedBlockTypes() {
            return java.util.EnumSet.allOf(BlockType.class);
        }
    }

    private final NetworkParameters params = new SecurityTestParams();

    private Token equityToken(String tokenid, Sha256Hash tokenBlockHash) {
        Token token = new Token(tokenid, "ACME");
        token.setTokentype(TokenType.token.ordinal());
        token.setDecimals(0);
        token.setSignnumber(1);
        token.setConfirmed(true);
        token.setBlockHash(tokenBlockHash);
        TokenKeyValues values = new TokenKeyValues();
        KeyValue kv = new KeyValue();
        kv.setKey(SecurityProfile.ASSET_CLASS_KEY);
        kv.setValue(SecurityProfile.EQUITY);
        values.addKeyvalue(kv);
        token.setTokenKeyValues(values);
        return token;
    }

    /**
     * Token confirmation for these mocked-store tests is branch/canonical, not
     * the node-local {@code Token.confirmed} flag used by earlier fixtures.
     */
    private static void confirmToken(BlockStoreInterface store, Sha256Hash tokenBlockHash) throws Exception {
        Sha256Hash beacon = Sha256Hash.of(("token-beacon-" + tokenBlockHash)
                .getBytes(StandardCharsets.UTF_8));
        when(store.getRewardChainLength(tokenBlockHash)).thenReturn(-1L);
        when(store.getConfirmingBeacon(tokenBlockHash)).thenReturn(beacon);
        when(store.getRewardChainLength(beacon)).thenReturn(5L);
        when(store.getRewardConfirmedAtHeight(5L))
                .thenReturn(new TXReward(beacon, true, false, Sha256Hash.ZERO_HASH, null, 5L));
    }

    /**
     * Canonical confirmation for an action row's owning block: durable
     * confirming-beacon provenance backed by the unique confirmed reward row at
     * its chainlength (never the node-local {@code blocks.confirmed} flag).
     */
    private static void confirmActionBlock(BlockStoreInterface store, Sha256Hash actionBlockHash)
            throws Exception {
        Sha256Hash beacon = Sha256Hash.of(("action-beacon-" + actionBlockHash)
                .getBytes(StandardCharsets.UTF_8));
        when(store.getRewardChainLength(actionBlockHash)).thenReturn(-1L);
        when(store.getConfirmingBeacon(actionBlockHash)).thenReturn(beacon);
        when(store.getRewardChainLength(beacon)).thenReturn(6L);
        when(store.getRewardConfirmedAtHeight(6L))
                .thenReturn(new TXReward(beacon, true, false, Sha256Hash.ZERO_HASH, null, 6L));
    }

    private SecurityActionInfo action(String tokenid, long sequence) {
        SecurityActionInfo a = new SecurityActionInfo();
        a.setActionType(SecurityActionType.CASH_DIVIDEND.name());
        a.setAssetClass(SecurityProfile.EQUITY);
        a.setTokenId(tokenid);
        a.setSequence(sequence);
        a.setRecordChainlength(10);
        a.setExChainlength(9);
        a.setPayChainlength(11);
        a.setTermsHash("terms");
        a.setLegalDocHash("legal");
        Sha256Hash leaf = SecurityMerkle.leafHash("placeholder", "addr", BigInteger.TEN);
        a.setEntitlementRoot(Utils.HEX.encode(leaf.getBytes()));
        a.setEntitlementTotal(BigInteger.TEN);
        a.setPayoutTokenId("payout-token");
        a.setPayoutPool(BigInteger.TEN);
        a.setAmountPerUnit(BigInteger.ONE);
        return a;
    }

    private Block actionBlock(SecurityActionInfo action, PQKey signer, String chainId) throws Exception {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_SECURITY_ACTION.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(SecurityActionInfo.DATA_CLASS_NAME);
        tx.setData(action.toByteArray());
        SignatureBundle signature = signer.sign(SecurityActionInfo.signingHash(chainId, action));
        MultiSignBy by = new MultiSignBy();
        by.setTokenid(action.getTokenId());
        by.setAddress(signer.toAddress(params).toBase58());
        by.setPublickey(Utils.HEX.encode(signer.getPubKey()));
        by.setSignature(Utils.HEX.encode(signature.serialize()));
        tx.setDataSignature(Json.jsonmapper().writeValueAsBytes(MultiSignByRequest.create(List.of(by))));
        block.addTransaction(tx);
        return block;
    }

    private SolidityContext context(Block block, BlockStoreInterface store, ServiceBase base) {
        return SolidityContext.builder().block(block).store(store).height(1)
                .chainlength(20).confirmation(true)
                .throwExceptions(false).base(base).build();
    }

    private ServiceBase base() {
        return base(params);
    }

    private ServiceBase base(NetworkParameters networkParameters) {
        ServiceBase base = mock(ServiceBase.class);
        when(base.getNetworkParameters()).thenReturn(networkParameters);
        return base;
    }

    /**
     * A block that is not confirmed yet has no authoritative chainlength (-1)
     * when checkFull runs. That used to fail the activation gate, so every
     * security block was permanently Invalid. checkFull must accept a
     * well-formed block and leave the chain-state rules to pre-confirm.
     */
    @Test
    void wellFormedSecurityBlocksAreSolidBeforeTheyHaveAChainlength() throws Exception {
        ClaimScenario s = claimScenario(BigInteger.valueOf(100), BigInteger.valueOf(100), BigInteger.valueOf(100));
        SolidityContext claimCtx = SolidityContext.builder().block(s.claimBlock).store(s.store).height(1)
                .chainlength(-1).confirmation(true).throwExceptions(false).base(base()).build();
        assertEquals(SolidityState.State.Success, new SecurityClaimHandler().checkFull(claimCtx).getState());

        PQKey issuer = PQKey.createNew();
        Block actionBlock = actionBlock(action(Utils.HEX.encode(issuer.getPubKey()), 1), issuer,
                params.getChainId());
        SolidityContext actionCtx = SolidityContext.builder().block(actionBlock).store(mock(BlockStoreInterface.class))
                .height(1).chainlength(-1).confirmation(true).throwExceptions(false).base(base()).build();
        assertEquals(SolidityState.State.Success, new SecurityActionHandler().checkFull(actionCtx).getState());
    }

    /**
     * M-E: two claims with the same nullifier referenced by one beacon. The
     * first one's confirmed flag is only queued (flushed at the end of the
     * pass), so the second used to pass pre-confirm as well.
     */
    @Test
    void aNullifierConfirmedEarlierInTheSamePassIsAlreadyUsed() throws Exception {
        ClaimScenario s = claimScenario(BigInteger.valueOf(100), BigInteger.valueOf(100), BigInteger.valueOf(100));
        Sha256Hash firstClaim = Sha256Hash.of("first-claim-same-pass".getBytes(StandardCharsets.UTF_8));
        UserData firstRow = new UserData();
        firstRow.setBlockhash(firstClaim);
        firstRow.setDataclassname(SecurityActionSupport.CLAIM_DATA_CLASS);
        firstRow.setData(s.claimBlock.getTransactions().get(0).getData());
        firstRow.setBlocktype(BlockType.BLOCKTYPE_SECURITY_CLAIM.ordinal());
        when(s.store.getUserDataListByBlocktype(BlockType.BLOCKTYPE_SECURITY_CLAIM.ordinal()))
                .thenReturn(List.of(firstRow));

        boolean[] verdicts = new boolean[2];
        Throwable[] failure = new Throwable[1];
        // The pass queue is thread-local: run in a throwaway thread so the
        // queued row never leaks into another test.
        Thread pass = new Thread(() -> {
            try {
                verdicts[0] = new SecurityClaimHandler().checkPreConfirm(context(s.claimBlock, s.store, base()));
                net.bigtai.server.service.base.ServiceBaseConfirmation.queueBlockEvaluation(firstClaim, 20, true,
                        s.store);
                verdicts[1] = new SecurityClaimHandler().checkPreConfirm(context(s.claimBlock, s.store, base()));
            } catch (Throwable t) {
                failure[0] = t;
            }
        });
        pass.start();
        pass.join();
        if (failure[0] != null) {
            throw new AssertionError(failure[0]);
        }
        assertTrue(verdicts[0], "an unconfirmed duplicate outside this pass does not consume the nullifier");
        assertFalse(verdicts[1], "a duplicate confirmed earlier in this pass has consumed the nullifier");
    }

    @Test
    void shortPayoutCannotConsumeTheEntitlement() throws Exception {
        // The Merkle leaf proves amount=100. payoutAmount is self-declared, so
        // paying only 1 used to satisfy the old check and burn the nullifier.
        ClaimScenario s = claimScenario(BigInteger.valueOf(100), BigInteger.ONE, BigInteger.ONE);
        assertFalse(new SecurityClaimHandler().checkPreConfirm(context(s.claimBlock, s.store, base())));
    }

    @Test
    void payoutToDenylistedAddressIsRejected() throws Exception {
        ClaimScenario s = claimScenario(BigInteger.valueOf(100), BigInteger.valueOf(100), BigInteger.valueOf(100));
        stubDenylist(s.store, s.tokenid, s.address);
        assertFalse(new SecurityClaimHandler().checkPreConfirm(context(s.claimBlock, s.store, base())));
    }

    @Test
    void aHardeningHeightDoesNotReopenTheLegacyClaimRules() throws Exception {
        // D3/F7: hardening binds from block 0 on ORDER, so the old
        // "below the activation height" verdict no longer exists. A parameter
        // object that still carries a later height must NOT reopen the two
        // defects; the guard refuses such a configuration at startup, and the
        // handler stays hardened if one is supplied directly.
        NetworkParameters legacy = new SecurityTestParams(false);

        ClaimScenario shortPayout = claimScenario(BigInteger.valueOf(100), BigInteger.ONE, BigInteger.ONE);
        assertFalse(new SecurityClaimHandler()
                .checkPreConfirm(context(shortPayout.claimBlock, shortPayout.store, base(legacy))));

        ClaimScenario denied = claimScenario(BigInteger.valueOf(100), BigInteger.valueOf(100),
                BigInteger.valueOf(100));
        stubDenylist(denied.store, denied.tokenid, denied.address);
        assertFalse(new SecurityClaimHandler()
                .checkPreConfirm(context(denied.claimBlock, denied.store, base(legacy))));
    }

    private void stubDenylist(BlockStoreInterface store, String tokenid, String address) throws Exception {
        StablecoinPolicy policy = new StablecoinPolicy();
        policy.setTokenid(tokenid);
        policy.setPolicyversion(1);
        policy.setModeEnum(StablecoinPolicyMode.DENYLIST);
        policy.setEntries(List.of(StablecoinPolicy.addressHash(address)));
        policy.setListRoot(StablecoinPolicy.computeListRoot(policy.getEntries()));

        Sha256Hash policyHash = Sha256Hash.of("policy-block".getBytes(StandardCharsets.UTF_8));
        UserData policyRow = new UserData();
        policyRow.setBlockhash(policyHash);
        policyRow.setData(policy.toByteArray());
        policyRow.setPubKey(tokenid);
        policyRow.setBlocktype(BlockType.BLOCKTYPE_STABLECOIN_POLICY.ordinal());
        net.bigtai.core.BlockEvaluation eval = new net.bigtai.core.BlockEvaluation();
        eval.setConfirmed(true);
        eval.setChainlength(1);

        when(store.getUserDataListWithBlocktypePubKeyList(
                eq(BlockType.BLOCKTYPE_STABLECOIN_POLICY.ordinal()), anyList())).thenReturn(List.of(policyRow));
        when(store.getBlockEvaluationsByhashs(policyHash)).thenReturn(eval);
        Sha256Hash beacon = Sha256Hash.of("policy-beacon".getBytes(StandardCharsets.UTF_8));
        when(store.getConfirmingBeacon(policyHash)).thenReturn(beacon);
        when(store.getRewardChainLength(beacon)).thenReturn(1L);
        when(store.getRewardConfirmedAtHeight(1L))
                .thenReturn(new TXReward(beacon, true, false, Sha256Hash.ZERO_HASH, null, 1L));
    }

    private static final class ClaimScenario {
        Block claimBlock;
        BlockStoreInterface store;
        String tokenid;
        String address;
    }

    /** A valid dividend claim for {@code amount}, paying {@code paidToHolder} units. */
    private ClaimScenario claimScenario(BigInteger amount, BigInteger payoutAmount, BigInteger paidToHolder)
            throws Exception {
        PQKey issuer = PQKey.createNew();
        PQKey holder = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Sha256Hash tokenBlockHash = Sha256Hash.of(("equity-" + amount + "-" + paidToHolder)
                .getBytes(StandardCharsets.UTF_8));
        Token token = equityToken(tokenid, tokenBlockHash);

        String address = net.bigtai.core.Address.fromHash160(params,
                Utils.sha256hash160(holder.getPubKey())).toBase58();
        String addressHash = SecurityActionSupport.addressHash(address);
        SecurityActionInfo action = action(tokenid, 1);
        action.setPayoutTokenId(tokenid);
        action.setAmountPerUnit(BigInteger.ONE);
        action.setPayoutPool(amount);
        Sha256Hash leaf = SecurityMerkle.leafHash(action.computeActionId(), addressHash, amount);
        action.setEntitlementRoot(Utils.HEX.encode(leaf.getBytes()));
        action.setEntitlementTotal(amount);

        Sha256Hash actionBlockHash = Sha256Hash.of(("action-" + amount + "-" + paidToHolder)
                .getBytes(StandardCharsets.UTF_8));
        UserData actionRow = new UserData();
        actionRow.setBlockhash(actionBlockHash);
        actionRow.setDataclassname(SecurityActionSupport.ACTION_DATA_CLASS);
        actionRow.setData(action.toByteArray());
        actionRow.setPubKey(action.computeActionId());
        actionRow.setBlocktype(BlockType.BLOCKTYPE_SECURITY_ACTION.ordinal());

        SecurityClaimInfo claim = new SecurityClaimInfo();
        claim.setActionId(action.computeActionId());
        claim.setClaimType(SecurityClaimType.DIVIDEND.name());
        claim.setAddressHash(addressHash);
        claim.setAmount(amount);
        claim.setPayoutTokenId(tokenid);
        claim.setPayoutAmount(payoutAmount);
        claim.setProof(List.of());
        claim.computeNullifier();

        Block claimBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_SECURITY_CLAIM.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(SecurityClaimInfo.DATA_CLASS_NAME);
        tx.setData(claim.toByteArray());
        Sha256Hash inputTx = Sha256Hash.of(("holder-input-" + paidToHolder).getBytes(StandardCharsets.UTF_8));
        tx.addInput(Sha256Hash.ZERO_HASH, inputTx, 0, new net.bigtai.script.Script(new byte[] {}));
        tx.addOutput(new Coin(paidToHolder, Utils.HEX.decode(tokenid)),
                net.bigtai.core.Address.fromBase58(params, address));
        claimBlock.addTransaction(tx);

        UTXO utxo = new UTXO();
        utxo.setAddress(address);
        utxo.setValue(new Coin(1, Utils.HEX.decode(tokenid)));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID(tokenid)).thenReturn(List.of(token));
        confirmToken(store, tokenBlockHash);
        confirmActionBlock(store, actionBlockHash);
        when(store.getUserDataListByBlocktype(BlockType.BLOCKTYPE_SECURITY_ACTION.ordinal()))
                .thenReturn(List.of(actionRow));
        when(store.getUserDataListByBlocktype(BlockType.BLOCKTYPE_SECURITY_CLAIM.ordinal()))
                .thenReturn(List.of());
        when(store.getUserDataListWithBlocktypePubKeyList(anyInt(), anyList())).thenReturn(List.of());
        when(store.getTransactionOutput(any(), eq(inputTx), anyLong())).thenReturn(utxo);

        ClaimScenario s = new ClaimScenario();
        s.claimBlock = claimBlock;
        s.store = store;
        s.tokenid = tokenid;
        s.address = address;
        return s;
    }

    @Test
    void validEquityActionPasses() throws Exception {
        PQKey issuer = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Sha256Hash tokenBlockHash = Sha256Hash.of("equity-token".getBytes(StandardCharsets.UTF_8));
        Token token = equityToken(tokenid, tokenBlockHash);
        SecurityActionInfo action = action(tokenid, 1);
        Block block = actionBlock(action, issuer, params.getChainId());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID(tokenid)).thenReturn(List.of(token));
        confirmToken(store, tokenBlockHash);
        when(store.getMultiSignAddressListByTokenidAndBlockHashHex(eq(tokenid), eq(tokenBlockHash)))
                .thenReturn(List.of(new MultiSignAddress(tokenid, "", Utils.HEX.encode(issuer.getPubKey()))));
        when(store.getUserDataListByBlocktype(anyInt())).thenReturn(List.of());
        when(store.getUserDataListWithBlocktypePubKeyList(anyInt(), anyList())).thenReturn(List.of());

        assertTrue(new SecurityActionHandler().checkPreConfirm(context(block, store, base())));
    }

    @Test
    void wrongSignerFails() throws Exception {
        PQKey issuer = PQKey.createNew();
        PQKey attacker = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Sha256Hash tokenBlockHash = Sha256Hash.of("equity-token-2".getBytes(StandardCharsets.UTF_8));
        Token token = equityToken(tokenid, tokenBlockHash);
        SecurityActionInfo action = action(tokenid, 1);
        Block block = actionBlock(action, attacker, params.getChainId());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID(tokenid)).thenReturn(List.of(token));
        confirmToken(store, tokenBlockHash);
        when(store.getMultiSignAddressListByTokenidAndBlockHashHex(eq(tokenid), eq(tokenBlockHash)))
                .thenReturn(List.of(new MultiSignAddress(tokenid, "", Utils.HEX.encode(issuer.getPubKey()))));
        when(store.getUserDataListByBlocktype(anyInt())).thenReturn(List.of());
        when(store.getUserDataListWithBlocktypePubKeyList(anyInt(), anyList())).thenReturn(List.of());

        assertFalse(new SecurityActionHandler().checkPreConfirm(context(block, store, base())));
    }

    @Test
    void wrongSequenceIsRejectedAtConfirmation() throws Exception {
        PQKey issuer = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Sha256Hash tokenBlockHash = Sha256Hash.of("equity-token-3".getBytes(StandardCharsets.UTF_8));
        Token token = equityToken(tokenid, tokenBlockHash);
        SecurityActionInfo action = action(tokenid, 2);
        Block block = actionBlock(action, issuer, params.getChainId());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID(tokenid)).thenReturn(List.of(token));
        confirmToken(store, tokenBlockHash);
        when(store.getMultiSignAddressListByTokenidAndBlockHashHex(eq(tokenid), eq(tokenBlockHash)))
                .thenReturn(List.of(new MultiSignAddress(tokenid, "", Utils.HEX.encode(issuer.getPubKey()))));
        when(store.getUserDataListByBlocktype(anyInt())).thenReturn(List.of());
        when(store.getUserDataListWithBlocktypePubKeyList(anyInt(), anyList())).thenReturn(List.of());

        boolean ok = new SecurityActionHandler().checkPreConfirm(context(block, store, base()));
        assertEquals(false, ok);
    }

    @Test
    void validClaimPassesAndBadProofFails() throws Exception {
        PQKey issuer = PQKey.createNew();
        PQKey holder = PQKey.createNew();
        String tokenid = Utils.HEX.encode(issuer.getPubKey());
        Sha256Hash tokenBlockHash = Sha256Hash.of("equity-token-4".getBytes(StandardCharsets.UTF_8));
        Token token = equityToken(tokenid, tokenBlockHash);

        String address = net.bigtai.core.Address.fromHash160(params,
                Utils.sha256hash160(holder.getPubKey())).toBase58();
        String addressHash = SecurityActionSupport.addressHash(address);
        BigInteger amount = BigInteger.valueOf(100);
        SecurityActionInfo action = action(tokenid, 1);
        action.setPayoutTokenId(tokenid);
        action.setAmountPerUnit(BigInteger.ONE);
        action.setPayoutPool(amount);
        Sha256Hash leaf = SecurityMerkle.leafHash(action.computeActionId(), addressHash, amount);
        action.setEntitlementRoot(Utils.HEX.encode(leaf.getBytes()));
        action.setEntitlementTotal(amount);

        Sha256Hash actionBlockHash = Sha256Hash.of("action-block".getBytes(StandardCharsets.UTF_8));
        UserData actionRow = new UserData();
        actionRow.setBlockhash(actionBlockHash);
        actionRow.setDataclassname(SecurityActionSupport.ACTION_DATA_CLASS);
        actionRow.setData(action.toByteArray());
        actionRow.setPubKey(action.computeActionId());
        actionRow.setBlocktype(BlockType.BLOCKTYPE_SECURITY_ACTION.ordinal());

        SecurityClaimInfo claim = new SecurityClaimInfo();
        claim.setActionId(action.computeActionId());
        claim.setClaimType(SecurityClaimType.DIVIDEND.name());
        claim.setAddressHash(addressHash);
        claim.setAmount(amount);
        claim.setPayoutTokenId(tokenid);
        claim.setPayoutAmount(amount);
        claim.setProof(List.of());
        claim.computeNullifier();

        Block claimBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_SECURITY_CLAIM.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(SecurityClaimInfo.DATA_CLASS_NAME);
        tx.setData(claim.toByteArray());
        Sha256Hash inputTx = Sha256Hash.of("holder-input".getBytes(StandardCharsets.UTF_8));
        tx.addInput(Sha256Hash.ZERO_HASH, inputTx, 0, new net.bigtai.script.Script(new byte[] {}));
        tx.addOutput(new Coin(amount, Utils.HEX.decode(tokenid)),
                net.bigtai.core.Address.fromBase58(params, address));
        claimBlock.addTransaction(tx);

        UTXO utxo = new UTXO();
        utxo.setAddress(address);
        utxo.setValue(new Coin(1, Utils.HEX.decode(tokenid)));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID(tokenid)).thenReturn(List.of(token));
        confirmToken(store, tokenBlockHash);
        confirmActionBlock(store, actionBlockHash);
        when(store.getUserDataListByBlocktype(BlockType.BLOCKTYPE_SECURITY_ACTION.ordinal()))
                .thenReturn(List.of(actionRow));
        when(store.getUserDataListByBlocktype(BlockType.BLOCKTYPE_SECURITY_CLAIM.ordinal()))
                .thenReturn(List.of());
        when(store.getTransactionOutput(any(), eq(inputTx), anyLong())).thenReturn(utxo);

        assertTrue(new SecurityClaimHandler().checkPreConfirm(context(claimBlock, store, base())));

        claim.setProof(List.of(Utils.HEX.encode(Sha256Hash.of("wrong".getBytes()).getBytes())));
        claimBlock.getTransactions().get(0).setData(claim.toByteArray());
        assertFalse(new SecurityClaimHandler().checkPreConfirm(context(claimBlock, store, base())));
    }
}
