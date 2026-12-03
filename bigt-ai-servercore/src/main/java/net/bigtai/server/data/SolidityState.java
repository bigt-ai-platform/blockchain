package net.bigtai.server.data;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TransactionOutPoint;

/*
 * define the state of block, for persistence 
 * MissingCalculation  BlockEvaluation.solid= 1
 * MissingPredecessor BlockEvaluation.solid= 0
 * Success BlockEvaluation.solid= 2 
 * Invalid  BlockEvaluation.solid= -1
 * Conflict with chainlength block  BlockEvaluation.solid= -chainlength
 * 
 */
public class SolidityState {

	public enum State {
		Success, Invalid, MissingPredecessor, MissingCalculation
	}

	private static final SolidityState successState = new SolidityState(State.Success, null, false);
	private static final SolidityState failState = new SolidityState(State.Invalid, null, false);

	private final State state;
	private final Sha256Hash missingDependency;
	private final boolean directlyMissing;
	/**
	 * C1 (2026-12-03 review): false when a BEACON was deferred because this
	 * node could not PROVE its proposer was the elected one. Such a beacon must
	 * not receive a reward-chain row: the row is what makes it visible to
	 * GHOST/fork choice, and a non-elected staker could otherwise publish a
	 * child of the tip that the whole mesh adopts as the head. Defaults to true
	 * for every other state.
	 */
	private final boolean beaconProposerProven;

	public SolidityState(State state, Sha256Hash missingDependency, boolean directlyMissing) {
		this(state, missingDependency, directlyMissing, true);
	}

	public SolidityState(State state, Sha256Hash missingDependency, boolean directlyMissing,
			boolean beaconProposerProven) {
		super();
		this.state = state;
		this.missingDependency = missingDependency;
		this.directlyMissing = directlyMissing;
		this.beaconProposerProven = beaconProposerProven;
	}

	public State getState() {
		return state;
	}

	public Sha256Hash getMissingDependency() {
		return missingDependency;
	}

	public boolean notSuccessState() {
		return this.state != successState.state;
	}

	public boolean isFailState() {
		return this.state == failState.state;
	}

	public static SolidityState getSuccessState() {
		return successState;
	}

	public static SolidityState getFailState() {
		return failState;
	}

	public boolean isDirectlyMissing() {
		return directlyMissing;
	}

	/** C1: false when a deferred beacon's elected proposer was not proven. */
	public boolean isBeaconProposerProven() {
		return beaconProposerProven;
	}

	public static SolidityState fromMissingCalculation(Sha256Hash prevBlockHash) {
		return new SolidityState(State.MissingCalculation, prevBlockHash, false);
	}

	/**
	 * C1: defer a beacon whose proposer this node cannot prove is the elected
	 * one, WITHOUT letting it into the reward chain. The state is still
	 * retryable (the election may become decidable later), but
	 * {@code ServiceBase.solidifyBlock} refuses to insert the reward row.
	 */
	public static SolidityState fromUnprovenProposer(Sha256Hash prevBlockHash) {
		return new SolidityState(State.MissingCalculation, prevBlockHash, false, false);
	}

	public static SolidityState from(Sha256Hash prevBlockHash, boolean directlyMissing) {
		return new SolidityState(State.MissingPredecessor, prevBlockHash, directlyMissing);
	}

	public static SolidityState from(TransactionOutPoint outpoint, boolean directlyMissing) {
		return new SolidityState(State.MissingPredecessor, outpoint.getBlockHash(), directlyMissing);
	}

	public static SolidityState fromReferenced(Sha256Hash prevBlockHash, boolean directlyMissing) {
		return new SolidityState(State.MissingPredecessor, prevBlockHash, directlyMissing);
	}

	public static SolidityState fromPrevReward(Sha256Hash prevBlockHash, boolean directlyMissing) {
		return new SolidityState(State.MissingPredecessor, prevBlockHash, directlyMissing);
	}

	@Override
	public String toString() {
		return "SolidityState [state=" + state + ", missingDependency=" + missingDependency + ", directlyMissing="
				+ directlyMissing + "]";
	}

}
