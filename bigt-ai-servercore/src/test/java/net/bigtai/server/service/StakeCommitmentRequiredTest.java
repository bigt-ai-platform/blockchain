package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockInvalidException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.store.BlockStoreInterface;

/**
 * H2 regression: every post-cut STAKE (including a configured genesis seed's
 * first STAKE) must publish its 32-byte RANDAO proposer commitment, and a
 * record naming a STAKE block without one can never fall back to the public
 * bootstrap reveal.
 */
class StakeCommitmentRequiredTest {

    private NetworkParameters params;
    private PQKey validator;
    private Block genesis;

    @BeforeEach
    void setUp() throws Exception {
        params = TestParams.get();
        validator = PQKey.createNew();
        genesis = UtilGeneseBlock.createGenesis(params);
    }

    @Test
    void aStakeWithAValidCommitmentPassesDepositValidation() throws Exception {
        Block stake = stakeBlock(RandaoService.proposerCommitment(validator));
        Object result = invokeCheck(stake, store(null));
        assertFalse(((net.bigtai.server.data.SolidityState) result).notSuccessState(),
                "a proof STAKE carrying its 32-byte commitment passes deposit validation");
    }

    @Test
    void aStakeWithoutTheCommitmentIsInvalid() throws Exception {
        Block stake = stakeBlock(null);
        Throwable thrown = invokeCheckExpectingFailure(stake, store(null));
        assertNotNull(thrown, "a proof-only STAKE without a RANDAO commitment must be rejected");
        assertTrueMessage(thrown, "RANDAO");
    }

    @Test
    void applyRejectsAStakeWithoutTheCommitment() throws Exception {
        Block stake = stakeBlock(null);
        assertFalse(new StakeService().applyStakeBlockChanged(stake, store(null), -1L, null),
                "the apply path must reject an uncommitted post-cut STAKE");
    }

    @Test
    void aStakeRecordNamingAStakeBlockCannotUseTheBootstrapReveal() throws Exception {
        // A malformed post-cut STAKE block (no commitment) is still readable
        // through the record's block hash. The old rule treated the null
        // commitment as an uncommitted genesis seed and accepted the public
        // deterministic bootstrap reveal.
        Block malformedStake = stakeBlock(null);
        StakeRecord record = new StakeRecord(validator.getPubKey(), BigInteger.TEN,
                validator.getPubKeyHash());
        record.setBlockHash(malformedStake.getHash());
        BlockStoreInterface store = store(malformedStake);

        assertNull(RandaoService.proposerCommitmentFor(record, store),
                "precondition: the malformed stake block carries no commitment");

        SlotData bootstrap = new SlotData(9L, 0L, 0L, Sha256Hash.ZERO_HASH);
        bootstrap.setProposerReveal(RandaoService.bootstrapProposerReveal(validator.getPubKey(), 9L));
        assertFalse(RandaoService.verifyProposerReveal(record, bootstrap, store),
                "a STAKE-backed record may not verify with the bootstrap reveal");
        assertNull(RandaoService.proposerRevealForProposal(record, validator, 9L, store),
                "a STAKE-backed record may not build a proposal with the bootstrap reveal");
    }

    @Test
    void aBlocklessGenesisSeedStillUsesTheBootstrapReveal() throws Exception {
        StakeRecord seed = new StakeRecord(validator.getPubKey(), BigInteger.TEN,
                validator.getPubKeyHash());
        SlotData good = new SlotData(9L, 0L, 0L, Sha256Hash.ZERO_HASH);
        good.setProposerReveal(RandaoService.bootstrapProposerReveal(validator.getPubKey(), 9L));
        assertEquals(true, RandaoService.verifyProposerReveal(seed, good, store(null)));
        assertNotNull(RandaoService.proposerRevealForProposal(seed, validator, 9L, store(null)));
    }

    private Block stakeBlock(byte[] commitment) throws Exception {
        Block stake = Block.createBlock(params, genesis, genesis);
        stake.setBlockType(BlockType.BLOCKTYPE_STAKE);
        stake.setHeight(1L);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        Sha256Hash fundingBlock = Sha256Hash.of("funding-block".getBytes());
        Sha256Hash fundingTx = Sha256Hash.of("funding-tx".getBytes());
        byte[] proof = validator.sign(StakeService.stakeProofHash(validator.getPubKeyHash(),
                fundingBlock, fundingTx, 0L)).serialize();
        tx.setData(StakeService.buildStakeDepositData(validator.getPubKey(),
                validator.getPubKeyHash(), proof, commitment));
        tx.addInput(fundingBlock, fundingTx, 0L, new net.bigtai.script.Script(new byte[0]));
        tx.addOutput(new Coin(StakeService.MIN_STAKE, NetworkParameters.BIGT_AI_TOKENID), validator);
        stake.addTransaction(tx);
        stake.invalidateTransactionHashes();
        return stake;
    }

    private Object invokeCheck(Block stake, BlockStoreInterface store) throws Exception {
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null, null);
        Method method = ServiceBaseCheck.class.getDeclaredMethod("checkStakeDepositSolidity",
                Block.class, boolean.class, BlockStoreInterface.class);
        method.setAccessible(true);
        return method.invoke(check, stake, true, store);
    }

    private Throwable invokeCheckExpectingFailure(Block stake, BlockStoreInterface store) throws Exception {
        try {
            invokeCheck(stake, store);
            return null;
        } catch (InvocationTargetException e) {
            return e.getCause();
        }
    }

    private static void assertTrueMessage(Throwable thrown, String fragment) {
        assertNotNull(thrown.getMessage());
        assertEquals(true, thrown instanceof BlockInvalidException,
                "expected BlockInvalidException, got " + thrown);
        assertEquals(true, thrown.getMessage().contains(fragment),
                "message should mention " + fragment + ": " + thrown.getMessage());
    }

    private BlockStoreInterface store(Block stake) {
        Map<String, Object> ignored = new HashMap<>();
        return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "get": {
                            Sha256Hash hash = (Sha256Hash) args[0];
                            if (genesis.getHash().equals(hash)) {
                                return genesis;
                            }
                            if (stake != null && stake.getHash().equals(hash)) {
                                return stake;
                            }
                            return null;
                        }
                        case "getStakeDeposit":
                            return null;
                        case "getParams":
                            return params;
                        case "toString":
                            return "StakeCommitmentTestStore";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == int.class) {
            return 0;
        }
        return 0;
    }
}
