package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeBond;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * STK-N1 (2026-12-11 review): undoing a slash after the validator withdrew must
 * still restore its bonds. {@code undoAppliedContainer} used to read the bond
 * rows only when {@code getStakeDeposit} returned a live stake row, so a
 * withdrawn validator's bonds stayed burned on this node (spendable on peers).
 * The fixture is a withdrawn validator: no stake row, a burned bond row.
 */
class SlashUndoRestoresWithdrawnBondsTest {

    private final NetworkParameters params = TestParams.get();

    @Test
    void undoSlashRestoresAndUnburnsBondsWhenTheStakeRowIsGone() throws Exception {
        PQKey validator = PQKey.createNew();
        Block genesis = net.bigtai.core.UtilGeneseBlock.createGenesis(params);
        Block slashing = slashingBlock(genesis, validator);

        Sha256Hash bondBlock = Sha256Hash.of("withdrawn-stake-block".getBytes());
        Sha256Hash bondTx = Sha256Hash.of("withdrawn-stake-tx".getBytes());
        StakeBond bond = new StakeBond();
        bond.setBlockHash(bondBlock);
        bond.setTxHash(bondTx);
        bond.setOutputIndex(0);
        bond.setPubkey(validator.getPubKey());
        bond.setAmount(BigInteger.valueOf(32_000_000_000L));
        bond.setBurnedAt(640L);
        bond.setBurnedBy(slashing.getHash());

        List<String> calls = new ArrayList<>();
        BlockStoreInterface store = new StoreHandler(slashing, bond, calls).proxy();

        StakeService service = new StakeService();
        set(service, "networkParameters", params);
        set(service, "serverConfiguration", null);

        Method undo = StakeService.class.getDeclaredMethod("undoAppliedContainer",
                Block.class, BlockStoreInterface.class, boolean.class);
        undo.setAccessible(true);
        boolean undone = (boolean) undo.invoke(service, slashing, store, true);

        assertTrue(undone, "the applied container must be undone");
        assertTrue(calls.contains("clearStakeBondBurnedBy"), "the slash's burn mark must be cleared");
        assertTrue(calls.contains("updateTransactionOutputSpent:false:null"),
                "the ZERO_HASH confiscation must be un-spent");
    }

    private Block slashingBlock(Block parent, PQKey validator) throws Exception {
        AttestationData a1 = signedAttestation(validator, "head-a", 1);
        AttestationData a2 = signedAttestation(validator, "head-b", 2);
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        block.setHeight(20);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        Map<String, Object> data = new HashMap<>();
        data.put("attestation1", a1);
        data.put("attestation2", a2);
        tx.setData(net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(data));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private AttestationData signedAttestation(PQKey key, String head, long slot) {
        AttestationData a = new AttestationData();
        a.setValidatorPubkey(key.getPubKey());
        a.setSlot(slot);
        a.setEpoch(0);
        a.setSourceEpoch(0);
        a.setTargetEpoch(0);
        a.setBeaconBlockHash(Sha256Hash.of(head.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        a.setSignature(key.sign(a.signingHash(params)).serialize());
        return a;
    }

    private static void set(Object target, String field, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static String describe(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof byte[] bytes) {
            return Utils.HEX.encode(bytes);
        }
        return String.valueOf(value);
    }

    /** A withdrawn validator: no stake row, one burned bond, ZERO_HASH spend. */
    private static final class StoreHandler implements java.lang.reflect.InvocationHandler {
        private final Block slashing;
        private final StakeBond bond;
        private final List<String> calls;

        StoreHandler(Block slashing, StakeBond bond, List<String> calls) {
            this.slashing = slashing;
            this.bond = bond;
            this.calls = calls;
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    SlashUndoRestoresWithdrawnBondsTest.class.getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {                case "getStakeDeposit":
                    return null; // withdrawn: the aggregate row is gone
                case "getStakeBondsIncludingBurned":
                    return new ArrayList<>(List.of(bond));
                case "getStakeBondBurns":
                    return new ArrayList<Sha256Hash>();
                case "getTransactionOutput": {
                    UTXO burned = new UTXO();
                    burned.setBlockHash(bond.getBlockHash());
                    burned.setHash(bond.getTxHash());
                    burned.setIndex(bond.getOutputIndex());
                    burned.setSpenderBlockHash(Sha256Hash.ZERO_HASH);
                    burned.setSpent(true);
                    burned.setValue(new Coin(BigInteger.TEN, NetworkParameters.BIGT_AI_TOKENID));
                    return burned;
                }
                case "getPosState": {
                    String service = (String) args[0];
                    String key = (String) args[1];
                    if (StakeService.SLASH_EVIDENCE_SERVICE.equals(service)
                            && key.startsWith("a_")) {
                        return slashing.getHash().getBytes();
                    }
                    return null;
                }
                case "updateTransactionOutputSpent":
                    calls.add("updateTransactionOutputSpent:" + args[3] + ":" + describe(args[4]));
                    return null;
                case "clearStakeBondBurnedBy":
                    calls.add("clearStakeBondBurnedBy");
                    return null;
                case "toString":
                    return "withdrawn-bond-store";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    }
                    if (method.getReturnType() == long.class) {
                        return -1L;
                    }
                    if (method.getReturnType() == int.class) {
                        return 0;
                    }
                    if (method.getReturnType() == List.class) {
                        return new ArrayList<>();
                    }
                    return null;
            }
        }
    }
}
