package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import net.bigtai.core.OrderRecord;
import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.VerificationException.InvalidTransactionDataException;

public class OrderPayoutConservationTest {

	private static final String TOKEN = "tokenA";
	private static final String BASE = "baseToken";

	private static OrderRecord order(long offerValue, String offerToken) {
		return new OrderRecord(Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, BigInteger.valueOf(offerValue), offerToken,
				true, true, null, BigInteger.ZERO, BASE, new byte[] { 1 }, 0L, 0L, "BUY", "addr", BASE,
				BigInteger.ONE, 0);
	}

	private static TreeMap<ByteBuffer, TreeMap<String, BigInteger>> payouts(String token, long amount) {
		TreeMap<ByteBuffer, TreeMap<String, BigInteger>> p = new TreeMap<>();
		TreeMap<String, BigInteger> byToken = new TreeMap<>();
		byToken.put(token, BigInteger.valueOf(amount));
		p.put(ByteBuffer.wrap(new byte[] { 9 }), byToken);
		return p;
	}

	@Test
	public void balancedPayoutPasses() {
		List<OrderRecord> escrowed = List.of(order(100, TOKEN));
		assertDoesNotThrow(() -> ServiceBaseOrder.assertPayoutConservation(escrowed, List.of(), payouts(TOKEN, 100)));
	}

	@Test
	public void legacyPredicateStillAllowsTruncationDust() {
		// L0 and pre-activation replay keep the historical verdict: a payout
		// that leaves truncation dust behind was accepted before hardening, so
		// replaying the same beacon must not start rejecting it now.
		List<OrderRecord> escrowed = List.of(order(100, TOKEN));
		assertDoesNotThrow(() -> ServiceBaseOrder.assertPayoutConservation(escrowed, List.of(),
				payouts(TOKEN, 99), false));
	}

	@Test
	public void legacyPredicateStillRejectsMinting() {
		List<OrderRecord> escrowed = List.of(order(100, TOKEN));
		assertThrows(InvalidTransactionDataException.class,
				() -> ServiceBaseOrder.assertPayoutConservation(escrowed, List.of(), payouts(TOKEN, 101), false));
	}

	@Test
	public void missingPayoutIsRejected() {
		// Escrow removed 100 but only 99 paid: truncation dust is NOT allowed,
		// because it would silently burn value from the settlement.
		List<OrderRecord> escrowed = List.of(order(100, TOKEN));
		assertThrows(InvalidTransactionDataException.class,
				() -> ServiceBaseOrder.assertPayoutConservation(escrowed, List.of(), payouts(TOKEN, 99)));
	}

	@Test
	public void payoutWithoutEscrowIsRejected() {
		List<OrderRecord> escrowed = List.of(order(100, TOKEN));
		TreeMap<ByteBuffer, TreeMap<String, BigInteger>> p = payouts(TOKEN, 100);
		p.get(ByteBuffer.wrap(new byte[] { 9 })).put(BASE, BigInteger.ONE);
		assertThrows(InvalidTransactionDataException.class,
				() -> ServiceBaseOrder.assertPayoutConservation(escrowed, List.of(), p),
				"a token nobody escrowed must not be minted by the payout transaction");
	}

	@Test
	public void partialFillUsesRemainingEscrow() {
		List<OrderRecord> escrowed = List.of(order(100, TOKEN));
		List<OrderRecord> remaining = List.of(order(40, TOKEN));
		assertDoesNotThrow(
				() -> ServiceBaseOrder.assertPayoutConservation(escrowed, remaining, payouts(TOKEN, 60)));
	}

	@Test
	public void overPayoutIsRejected() {
		List<OrderRecord> escrowed = List.of(order(100, TOKEN));
		assertThrows(InvalidTransactionDataException.class,
				() -> ServiceBaseOrder.assertPayoutConservation(escrowed, List.of(), payouts(TOKEN, 101)));
	}

	@Test
	public void multiTokenBalancesAreIndependent() {
		List<OrderRecord> escrowed = List.of(order(100, TOKEN), order(50, BASE));
		TreeMap<ByteBuffer, TreeMap<String, BigInteger>> p = new TreeMap<>();
		TreeMap<String, BigInteger> byToken = new TreeMap<>();
		byToken.put(TOKEN, BigInteger.valueOf(100));
		byToken.put(BASE, BigInteger.valueOf(50));
		p.put(ByteBuffer.wrap(new byte[] { 9 }), byToken);
		assertDoesNotThrow(() -> ServiceBaseOrder.assertPayoutConservation(escrowed, List.of(), p));
	}
}
