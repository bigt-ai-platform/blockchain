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

import static net.bigtai.core.Sha256Hash.hashTwice;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;

import jakarta.annotation.Nullable;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.base.Preconditions;
import com.google.common.collect.ImmutableList;

import net.bigtai.crypto.pq.KeyBundle;
import net.bigtai.crypto.pq.PQScriptUtils;
import net.bigtai.crypto.pq.SignatureBundle;

import net.bigtai.exception.ProtocolException;
import net.bigtai.exception.VerificationException;
import net.bigtai.exception.VerificationException.CoinbaseDisallowedException;
import net.bigtai.exception.VerificationException.LargerThanMaxBlockSize;
import net.bigtai.exception.VerificationException.MerkleRootMismatchException;
import net.bigtai.exception.VerificationException.SigOpsException;
import net.bigtai.exception.VerificationException.TimeTravelerException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;

/**
 * <p>
 * A block is a group of transactions, and is one of the fundamental data
 * structures of the Bitcoin system. It records a set of {@link Transaction}s
 * together with some data that links it into a place in the global block
 * structure, and proves that a difficult calculation was done over its
 * contents. See <a href="http://bitcoin.net/bigtai.pdf">the white paper</a>
 * for more detail on blocks.
 * <p/>
 *
 * <p>
 * To get a block, you can either build one from the raw bytes you can get from
 * another implementation, or request one specifically using
 * </p>
 * 
 */
public class Block extends Message {
	private static final Logger log = LoggerFactory.getLogger(Block.class);

	// Fields defined as part of the protocol format.
	private long version;
	private Sha256Hash prevBlockHash;
	private Sha256Hash prevBranchBlockHash; // second predecessor
	private Sha256Hash merkleRoot;
	private long time;
	private long lastMiningRewardBlock; // last approved reward blocks max
	private BlockType blockType;
	private long height;

	/** Proposer post-quantum KeyBundle (nullable, not yet serialized to wire). */
	@Nullable
	private byte[] proposerKeyBundle;

	/** Proposer post-quantum SignatureBundle (nullable, not yet serialized to wire). */
	@Nullable
	private byte[] proposerSignatureBundle;

	/** If null, it means this object holds only the headers. */
	@Nullable
	List<Transaction> transactions;

	/** Stores the hash of the block. If null, getHash() will recalculate it. */
	private Sha256Hash hash;

	protected boolean headerBytesValid;
	protected boolean transactionBytesValid;

	// Blocks can be encoded in a way that will use more bytes than is optimal
	// (due to VarInts having multiple encodings)
	// MAX_BLOCK_SIZE must be compared to the optimal encoding, not the actual
	// encoding, so when parsing, we keep track
	// of the size of the ideal encoding in addition to the actual message size
	// (which Message needs)
	protected int optimalEncodingMessageSize;

	public Block(NetworkParameters params) {
		super(params);
	}

	public static Block setBlock2(NetworkParameters params, long setVersion) {
		return Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
				BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
	}

	public static Block createBlock(NetworkParameters networkParameters, Block r1, Block r2) {
		Block block = Block.setBlock7(networkParameters, r1.getHash(), r2.getHash(),
				BlockType.BLOCKTYPE_TRANSFER.name(), Math.max(r1.getTimeSeconds(), r2.getTimeSeconds()),
				Math.max(r1.getLastMiningRewardBlock(), r2.getLastMiningRewardBlock()));
		block.setHeight(Math.max(r1.getHeight(), r2.getHeight()) + 1);

		return block;
	}

	public static Block setBlock7(NetworkParameters params, Sha256Hash prevBlockHash, Sha256Hash prevBranchBlockHash,
			String blocktype, long minTime, long lastMiningRewardBlock) {
		Block a = new Block(params);
		// Set up a few basic things. We are not complete after this though.
		a.version = NetworkParameters.BLOCK_VERSION_GENESIS;
		a.lastMiningRewardBlock = lastMiningRewardBlock;
		a.time = System.currentTimeMillis() / 1000;
		if (a.time < minTime)
			a.time = minTime;
		a.prevBlockHash = prevBlockHash;
		a.prevBranchBlockHash = prevBranchBlockHash;

		a.blockType = BlockType.valueOf(blocktype);
		a.length = NetworkParameters.HEADER_SIZE;
		a.transactions = new ArrayList<>();
		return a;
	}

	/**
	 * Construct a block object from the Bitcoin wire format.
	 * 
	 * @param params       NetworkParameters object.
	 * @param payloadBytes the payload to extract the block from.
	 * @param serializer   the serializer to use for this message.
	 * @param length       The length of message if known. Usually this is provided
	 *                     when deserializing of the wire as the length will be
	 *                     provided as part of the header. If unknown then set to
	 *                     Message.UNKNOWN_LENGTH
	 */
	public static Block setBlock4(NetworkParameters params, byte[] payloadBytes, MessageSerializer serializer,
			int length) throws ProtocolException {
		return setBlock5(params, payloadBytes, 0, serializer, length);
	}

	/**
	 * Construct a block object from the Bitcoin wire format.
	 * 
	 * @param params       NetworkParameters object.
	 * @param payloadBytes the payload to extract the block from.
	 * @param offset       The location of the first payload byte within the array.
	 * @param serializer   the serializer to use for this message.
	 * @param length       The length of message if known. Usually this is provided
	 *                     when deserializing of the wire as the length will be
	 *                     provided as part of the header. If unknown then set to
	 *                     Message.UNKNOWN_LENGTH
	 */
	public static Block setBlock5(NetworkParameters params, byte[] payloadBytes, int offset,
			MessageSerializer serializer, int length) throws ProtocolException {
		Block a = new Block(params);
		a.setValues5(params, payloadBytes, offset, serializer, length);
		return a;
	}

	public boolean isBLOCKTYPE_INITIAL() {

		return getBlockType() == BlockType.BLOCKTYPE_INITIAL;

	}

	/**
	 * Parse transactions from the block.
	 * 
	 * @param transactionsOffset Offset of the transactions within the block. Useful
	 *                           for non-Bitcoin chains where the block header may
	 *                           not be a fixed size.
	 */
	protected void parseTransactions(final int transactionsOffset) throws ProtocolException {
		cursor = transactionsOffset;
		optimalEncodingMessageSize = NetworkParameters.HEADER_SIZE;
		if (payload.length == cursor) {
			// This message is just a header, it has no transactions.
			transactionBytesValid = false;
			return;
		}

		int numTransactions = (int) readVarInt();
		optimalEncodingMessageSize += VarInt.sizeOf(numTransactions);
		transactions = new ArrayList<>(numTransactions);
		for (int i = 0; i < numTransactions; i++) {
			Transaction tx = Transaction.fromTransaction6(params, payload, cursor, this, serializer, UNKNOWN_LENGTH);
			// Label the transaction as coming from the P2P network, so code
			// that cares where we first saw it knows.
			// tx.getConfidence().setSource(TransactionConfidence.Source.NETWORK);
			transactions.add(tx);
			cursor += tx.getMessageSize();
			optimalEncodingMessageSize += tx.getOptimalEncodingMessageSize();
		}
		transactionBytesValid = serializer.isParseRetainMode();
	}

	@Override
	protected void parse() throws ProtocolException {
		// header
		cursor = offset;
		version = readUint32();
		prevBlockHash = readHash();
		prevBranchBlockHash = readHash();
		merkleRoot = readHash();
		time = readInt64();
		lastMiningRewardBlock = readInt64();
		{
			String typeName = readStr();
			blockType = typeName.isEmpty() ? BlockType.BLOCKTYPE_TRANSFER : BlockType.valueOf(typeName);
		}
		height = readInt64();

		// Proposer PQ fields (always written for new blocks, backward compat for old)
		if (version > NetworkParameters.BLOCK_VERSION_GENESIS && cursor < offset + length) {
			proposerKeyBundle = readNullableBytes();
			proposerSignatureBundle = readNullableBytes();
		}
		// Consensus canonical encoding: the header bytes on the wire must be
		// exactly the canonical encoding of the decoded fields. A non-minimal
		// VarInt or any other re-encoding variant is rejected before admission
		// instead of becoming a second identity for the same decoded block.
		verifyCanonicalHeaderEncoding(cursor);
		final int headerEnd = cursor;

		hash = blockType == BlockType.BLOCKTYPE_BEACON ? null
				: Sha256Hash.wrapReversed(Sha256Hash.hashTwice(payload, offset, cursor - offset));
		headerBytesValid = serializer.isParseRetainMode();
		// The caller-supplied message length is authoritative when known: the
		// parsed header+body must consume exactly those bytes. Assigning
		// `length = cursor - offset` below must not silently discard trailing
		// bytes (which would let a padded variant parse as the original block).
		final int declaredLength = length;
		// transactions
		parseTransactions(cursor);
		if (declaredLength != UNKNOWN_LENGTH
				&& cursor != offset + declaredLength) {
			throw new ProtocolException("block payload does not match its declared length: parsed "
					+ (cursor - offset) + " of " + declaredLength + " bytes");
		}
		verifyCanonicalBodyEncoding(headerEnd, cursor);
		if (blockType == BlockType.BLOCKTYPE_BEACON) {
			// The declared header root must authenticate the body it was
			// received with. Do not silently replace it with a recomputed root:
			// a variant with a different header root is a different block (and
			// an invalid one when it does not match its contents).
			Sha256Hash declaredRoot = merkleRoot == null ? Sha256Hash.ZERO_HASH : merkleRoot;
			if (!declaredRoot.equals(calculateMerkleRoot())) {
				throw new ProtocolException("beacon header merkle root does not match its transactions");
			}
			// Reject a non-round-tripping SlotData BEFORE assigning an identity.
			// The beacon identity is the canonical commitment, never a hash of
			// the header's possibly separately-encoded wire bytes.
			if (transactions != null) {
				for (Transaction tx : transactions) {
					if (tx != null && SlotDataCodec.isSlotData(tx.getDataClassName())
							&& tx.getData() != null) {
						try {
							SlotDataCodec.requireCanonicalTransactionCarrier(params, tx);
						} catch (IOException e) {
							throw new ProtocolException("non-canonical beacon SlotData: " + e.getMessage());
						}
					}
				}
			}
			hash = BeaconCommitment.computeIdentity(this);
			if (hash == null) {
				throw new ProtocolException("beacon has no canonical SlotData identity");
			}
		}
		length = cursor - offset;
	}

	/**
	 * Reject any non-canonical body framing (VarInt transaction count, nested
	 * length prefixes, trailing/duplicate framing) before a block can be
	 * admitted or assigned an identity. The original wire bytes must equal the
	 * canonical re-encoding of the parsed fields.
	 */
	private void verifyCanonicalBodyEncoding(int bodyStart, int bodyEnd) throws ProtocolException {
		if (bodyStart == bodyEnd) {
			return; // header-only representation
		}
		try {
			ByteArrayOutputStream body = new ByteArrayOutputStream(Math.max(0, bodyEnd - bodyStart));
			int count = transactions == null ? 0 : transactions.size();
			body.write(new VarInt(count).encode());
			if (transactions != null) {
				for (Transaction tx : transactions) {
					if (tx == null) {
						throw new ProtocolException("null transaction in block body");
					}
					tx.bitcoinSerializeToStream(body);
				}
			}
			byte[] canonical = body.toByteArray();
			if (canonical.length != bodyEnd - bodyStart) {
				throw new ProtocolException("non-canonical block body encoding");
			}
			for (int i = 0; i < canonical.length; i++) {
				if (canonical[i] != payload[bodyStart + i]) {
					throw new ProtocolException("non-canonical block body encoding");
				}
			}
		} catch (IOException e) {
			throw new ProtocolException("block body could not be canonicalized", e);
		}
	}

	/** Exact wire artifact key for validation caches (never the semantic identity). */
	public Sha256Hash validationArtifactKey() {
		return Sha256Hash.twiceOf(unsafeBitcoinSerialize());
	}

	private void verifyCanonicalHeaderEncoding(int headerEnd) throws ProtocolException {
		try {
			ByteArrayOutputStream bos = new ByteArrayOutputStream(NetworkParameters.HEADER_SIZE);
			writeHeaderFields(bos, merkleRoot);
			byte[] canonical = bos.toByteArray();
			int wireLength = headerEnd - offset;
			if (canonical.length != wireLength) {
				throw new ProtocolException("non-canonical block header encoding");
			}
			for (int i = 0; i < canonical.length; i++) {
				if (canonical[i] != payload[offset + i]) {
					throw new ProtocolException("non-canonical block header encoding");
				}
			}
		} catch (IOException e) {
			throw new ProtocolException("block header could not be canonicalized", e);
		}
	}

	private byte[] readNullableBytes() {
		long len = readVarInt();
		if (len == 0) return null;
		byte[] data = readBytes((int) len);
		return data;
	}

	public int getOptimalEncodingMessageSize() {
		if (optimalEncodingMessageSize != 0)
			return optimalEncodingMessageSize;
		optimalEncodingMessageSize = bitcoinSerialize().length;
		return optimalEncodingMessageSize;
	}

	// default for testing
	void writeHeader(OutputStream stream) throws IOException {
		// try for cached write first
		if (headerBytesValid && payload != null && payload.length >= offset + NetworkParameters.HEADER_SIZE) {
			stream.write(payload, offset, NetworkParameters.HEADER_SIZE);
			return;
		}

		// fall back to manual write
		writeHeaderFields(stream, getMerkleRoot());
	}

	private void writeHeaderFields(OutputStream stream, Sha256Hash merkleRootToWrite) throws IOException {
		writeHeaderFields(stream, merkleRootToWrite, true);
	}

	private void writeHeaderFields(OutputStream stream, Sha256Hash merkleRootToWrite,
			boolean includeProposerBundles) throws IOException {
		Utils.uint32ToByteStreamLE(version, stream);
		stream.write(prevBlockHash.getReversedBytes());
		stream.write(prevBranchBlockHash.getReversedBytes());
		stream.write(merkleRootToWrite.getReversedBytes());
		Utils.int64ToByteStreamLE(time, stream);
		Utils.int64ToByteStreamLE(lastMiningRewardBlock, stream);
		{
			byte[] blockTypeName = (blockType != null ? blockType : BlockType.BLOCKTYPE_TRANSFER).name()
					.getBytes("UTF-8");
			stream.write(new VarInt(blockTypeName.length).encode());
			stream.write(blockTypeName);
		}
		Utils.int64ToByteStreamLE(height, stream);

		if (includeProposerBundles && version > NetworkParameters.BLOCK_VERSION_GENESIS) {
			writeNullableBytes(stream, proposerKeyBundle);
			writeNullableBytes(stream, proposerSignatureBundle);
		}
	}

	/**
	 * Hash of this block's HEADER as if its merkle root were
	 * {@code merkleRootOverride}. Never uses the cached header bytes and never
	 * mutates this block, so a caller can hash a header whose transaction set
	 * differs from the cached one (C-9 beacon commitment: the SlotData proposer
	 * signature is zeroed before hashing).
	 */
	public Sha256Hash calculateHeaderHash(Sha256Hash merkleRootOverride) {
		try {
			ByteArrayOutputStream bos = new UnsafeByteArrayOutputStream(NetworkParameters.HEADER_SIZE);
			writeHeaderFields(bos, merkleRootOverride);
			return Sha256Hash.wrapReversed(Sha256Hash.hashTwice(bos.toByteArray()));
		} catch (IOException e) {
			throw new RuntimeException(e); // Cannot happen.
		}
	}

	/**
	 * C3 (2026-12-23 review): beacon header hash over the common header fields,
	 * omitting the unused legacy header proposerKeyBundle/proposerSignatureBundle
	 * fields. One semantic beacon therefore has one consensus identity even if
	 * a peer sends a version that carries those fields.
	 */
	public Sha256Hash calculateBeaconHeaderHash(Sha256Hash merkleRootOverride) {
		try {
			ByteArrayOutputStream bos = new UnsafeByteArrayOutputStream(NetworkParameters.HEADER_SIZE);
			writeHeaderFields(bos, merkleRootOverride, false);
			return Sha256Hash.wrapReversed(Sha256Hash.hashTwice(bos.toByteArray()));
		} catch (IOException e) {
			throw new RuntimeException(e); // Cannot happen.
		}
	}

	private static void writeNullableBytes(OutputStream stream, byte[] data) throws IOException {
		if (data == null) {
			stream.write(new VarInt(0).encode());
		} else {
			stream.write(new VarInt(data.length).encode());
			stream.write(data);
		}
	}

	private void writeTransactions(OutputStream stream) throws IOException {
		// check for no transaction conditions first
		// must be a more efficient way to do this but I'm tired atm.
		if (transactions == null) {
			return;
		}

		// confirmed we must have transactions either cached or as objects.
		if (transactionBytesValid && payload != null && payload.length >= offset + length) {
			stream.write(payload, offset + NetworkParameters.HEADER_SIZE, length - NetworkParameters.HEADER_SIZE);
			return;
		}

		stream.write(new VarInt(transactions.size()).encode());
		for (Transaction tx : transactions) {
			tx.bitcoinSerialize(stream);
		}

	}

	/**
	 * Special handling to check if we have a valid byte array for both header and
	 * transactions
	 */
	@Override
	public byte[] bitcoinSerialize() {
		// we have completely cached byte array.
		if (headerBytesValid && transactionBytesValid) {
			Preconditions.checkNotNull(payload,
					"Bytes should never be null if headerBytesValid && transactionBytesValid");
			if (length == payload.length) {
				return payload;
			} else {
				// byte array is offset so copy out the correct range.
				byte[] buf = new byte[length];
				System.arraycopy(payload, offset, buf, 0, length);
				return buf;
			}
		}

		// At least one of the two cacheable components is invalid
		// so fall back to stream write since we can't be sure of the length.
		ByteArrayOutputStream stream = new UnsafeByteArrayOutputStream(
				length == UNKNOWN_LENGTH ? NetworkParameters.HEADER_SIZE + guessTransactionsLength() : length);
		try {
			writeHeader(stream);
			writeTransactions(stream);
		} catch (IOException e) {
			// Cannot happen, we are serializing to a memory stream.
		}
		return stream.toByteArray();
	}

	@Override
	protected void bitcoinSerializeToStream(OutputStream stream) throws IOException {
		writeHeader(stream);
		writeTransactions(stream);
	}

	/**
	 * Provides a reasonable guess at the byte length of the transactions part of
	 * the block. The returned value will be accurate in 99% of cases and in those
	 * cases where not will probably slightly oversize. This is used to preallocate
	 * the underlying byte array for a ByteArrayOutputStream. If the size is under
	 * the real value the only penalty is resizing of the underlying byte array.
	 */
	private int guessTransactionsLength() {
		if (transactionBytesValid)
			return payload.length - NetworkParameters.HEADER_SIZE;
		if (transactions == null)
			return 0;
		int len = VarInt.sizeOf(transactions.size());
		for (Transaction tx : transactions) {
			// 255 is just a guess at an average tx length
			len += tx.length == UNKNOWN_LENGTH ? 255 : tx.length;
		}
		return len;
	}

	@Override
	protected void unCache() {
		// Since we have alternate uncache methods to use internally this will
		// only ever be called by a child
		// transaction so we only need to invalidate that part of the cache.
		unCacheTransactions();
	}

	private void unCacheHeader() {
		headerBytesValid = false;
		if (!transactionBytesValid)
			payload = null;
		hash = null;
	}

	private void unCacheTransactions() {
		transactionBytesValid = false;
		if (!headerBytesValid)
			payload = null;
		// Current implementation has to uncache headers as well as any change
		// to a tx will alter the merkle root. In
		// future we can go more granular and cache merkle root separately so
		// rest of the header does not need to be
		// rewritten.
		unCacheHeader();
		// Clear merkleRoot last as it may end up being parsed during
		// unCacheHeader().
		merkleRoot = null;
	}

	/**
	 * Calculates the block hash by serializing the block and hashing the resulting
	 * bytes.
	 */
	private Sha256Hash calculateHash() {
		try {
			ByteArrayOutputStream bos = new UnsafeByteArrayOutputStream(NetworkParameters.HEADER_SIZE);
			writeHeader(bos);
			return Sha256Hash.wrapReversed(Sha256Hash.hashTwice(bos.toByteArray()));
		} catch (IOException e) {
			throw new RuntimeException(e); // Cannot happen.
		}
	}

	/** Returns the hash as hex string. */
	public String getHashAsString() {
		return getHash().toString();
	}

	/**
	 * Returns the hash of the block (which for a valid, solved block should be
	 * below the target). Big endian.
	 */
	@Override
	public Sha256Hash getHash() {
		if (hash == null) {
			if (blockType == BlockType.BLOCKTYPE_BEACON) {
				// Never fall back to the raw header hash for a beacon: two
				// separately encoded headers must not create two identities.
				Sha256Hash identity = BeaconCommitment.computeIdentity(this);
				if (identity == null) {
					throw new IllegalStateException("beacon has no canonical SlotData identity");
				}
				hash = identity;
			} else {
				hash = calculateHash();
			}
		}
		return hash;
	}

	/** Returns a copy of the block */
	public Block cloneAsHeader() {
		Block block = Block.setBlock2(params, NetworkParameters.BLOCK_VERSION_GENESIS);
		copyBitcoinHeaderTo(block);
		return block;
	}

	/** Copy the block into the provided block. */
	protected final void copyBitcoinHeaderTo(final Block block) {
		block.prevBlockHash = prevBlockHash;
		block.prevBranchBlockHash = prevBranchBlockHash;
		block.merkleRoot = getMerkleRoot();
		block.version = version;
		block.time = time;
		block.lastMiningRewardBlock = lastMiningRewardBlock;

		block.blockType = blockType;
		block.proposerKeyBundle = proposerKeyBundle != null ? Arrays.copyOf(proposerKeyBundle, proposerKeyBundle.length) : null;
		block.proposerSignatureBundle = proposerSignatureBundle != null ? Arrays.copyOf(proposerSignatureBundle, proposerSignatureBundle.length) : null;
		block.transactions = null;
		block.hash = getHash();
	}

	/**
	 * Returns a multi-line string containing a description of the contents of the
	 * block. Use for debugging purposes only.
	 */
	@Override
	public String toString() {
		StringBuilder s = new StringBuilder();
		s.append("   hash: ").append(getHashAsString()).append('\n');
		s.append("   version: ").append(version);
		s.append("   time: ").append(time).append(" (").append(Utils.dateTimeFormat(time * 1000)).append(")\n");
		s.append("   height: ").append(height).append("\n");
		s.append("   chain length: ").append(getLastMiningRewardBlock()).append("\n");
		s.append("   previous: ").append(getPrevBlockHash()).append("\n");
		s.append("   branch: ").append(getPrevBranchBlockHash()).append("\n");
		s.append("   merkle: ").append(getMerkleRoot()).append("\n");
		s.append("   blocktype: ").append(blockType).append("\n");
		if (transactions != null && !transactions.isEmpty()) {
			s.append("   ").append(transactions.size()).append(" transaction(s):\n");
			for (Transaction tx : transactions) {
				s.append(tx);
			}
		}
		return s.toString();
	}

	private void checkTimestamp() throws VerificationException {
		// Allow injection of a fake clock to allow unit testing.
		long currentTime = Utils.currentTimeSeconds();
		if (time > currentTime + NetworkParameters.ALLOWED_TIME_DRIFT)
			throw new TimeTravelerException();
	}

	private void checkSigOps() throws VerificationException {
		// Check there aren't too many signature verifications in the block.
		// This is an anti-DoS measure, see the
		// comments for MAX_BLOCK_SIGOPS.
		int sigOps = 0;
		if (transactions == null)
			return;
		for (Transaction tx : transactions) {
			sigOps += tx.getSigOpCount();
		}
		if (sigOps > NetworkParameters.MAX_BLOCK_SIGOPS)
			throw new SigOpsException();
	}

	private void checkMerkleRoot() throws VerificationException {
		Sha256Hash calculatedRoot = calculateMerkleRoot();
		if (!calculatedRoot.equals(merkleRoot)) {
			log.error("Merkle tree did not verify");
			throw new MerkleRootMismatchException();
		}
	}

	private Sha256Hash calculateMerkleRoot() {
		if (transactions == null)
			transactions = new ArrayList<>();
		List<Sha256Hash> leaves = new ArrayList<>(transactions.size());
		for (Transaction t : transactions) {
			// 2026-12-20 review item 19: commit the witness signatures too, so a
			// block whose only difference is dataSignature/pqSignatureBundle has
			// a different merkle root (and therefore block hash).
			leaves.add(t.getWitnessHash());
		}
		return merkleRootOf(leaves);
	}

	/**
	 * The block's merkle root over an explicit list of leaf hashes, using the
	 * same duplicated-last tree as {@link #calculateMerkleRoot()}. Exposed so a
	 * caller can recompute the root with one leaf substituted (C-9: the SlotData
	 * transaction hashed with the proposer signature zeroed).
	 */
	public static Sha256Hash merkleRootOf(List<Sha256Hash> leaves) {
		if (leaves == null || leaves.isEmpty())
			return Sha256Hash.ZERO_HASH;
		ArrayList<byte[]> tree = new ArrayList<>();
		for (Sha256Hash leaf : leaves) {
			tree.add(leaf.getBytes());
		}
		int levelOffset = 0; // Offset in the list where the currently processed
								// level starts.
		for (int levelSize = leaves.size(); levelSize > 1; levelSize = (levelSize + 1) / 2) {
			for (int left = 0; left < levelSize; left += 2) {
				int right = Math.min(left + 1, levelSize - 1);
				byte[] leftBytes = Utils.reverseBytes(tree.get(levelOffset + left));
				byte[] rightBytes = Utils.reverseBytes(tree.get(levelOffset + right));
				tree.add(Utils.reverseBytes(hashTwice(leftBytes, 0, 32, rightBytes, 0, 32)));
			}
			levelOffset += levelSize;
		}
		return Sha256Hash.wrap(tree.get(tree.size() - 1));
	}

	/**
	 * Checks the block data to ensure it follows the rules laid out in the network
	 * parameters. Specifically throws an exception if the timestamp is too far
	 * from what it should be. This is <b>not</b> everything that is required for
	 * a block to be valid, only what is checkable independent of the chain and
	 * without a transaction index.
	 *
	 */
	public void verifyHeader() throws VerificationException {
		checkTimestamp();
		if (blockType == BlockType.BLOCKTYPE_BEACON) {
			// C3 (2026-12-23 review): a beacon's proposer authority lives in
			// its SlotData commitment, never in the legacy header proposer
			// bundle fields. Reject a beacon that carries them so they cannot
			// be used as an alternate wire representation.
			if (proposerKeyBundle != null || proposerSignatureBundle != null)
				throw new VerificationException(
						"Beacon header must not carry unused proposer bundle fields");
		} else if (version > NetworkParameters.BLOCK_VERSION_GENESIS) {
			if (proposerKeyBundle == null || proposerSignatureBundle == null)
				throw new VerificationException("Block proposer PQ fields required at version " + version);
			if (!verifyProposer())
				throw new VerificationException("Block proposer PQ signature verification failed");
		}
	}

	/**
	 * Verify the proposer's post-quantum dual signature.
	 * Breaks the circular dependency by signing the header hash
	 * with the proposer signature field excluded.
	 */
	public boolean verifyProposer() {
		if (proposerKeyBundle == null || proposerSignatureBundle == null) {
			log.debug("No proposer PQ sigs to verify (version={})", version);
			return true;
		}
		try {
			KeyBundle keys = KeyBundle.deserialize(proposerKeyBundle);
			SignatureBundle sigs = SignatureBundle.deserialize(proposerSignatureBundle);
			byte[] signingHash = computeProposerSigningHash();
			// ML-DSA-87 is always required; an SLH-DSA signature is checked when
			// the bundle carries one, but it is never required. The height-based
			// dual-suite activation was removed (2026-12-02).
			return PQScriptUtils.verifyProposerSignature(keys, sigs, signingHash, false);
		} catch (Exception e) {
			log.warn("Block proposer verification failed: {}", e.getMessage());
			return false;
		}
	}

	/** Hash of the header including proposerKeyBundle but excluding proposerSignatureBundle
	 *  (signature excluded to break the circular signing dependency). */
	public byte[] computeProposerSigningHash() {
		try {
			ByteArrayOutputStream bos = new ByteArrayOutputStream();
			Utils.uint32ToByteStreamLE(version, bos);
			bos.write(prevBlockHash.getReversedBytes());
			bos.write(prevBranchBlockHash.getReversedBytes());
			bos.write(getMerkleRoot().getReversedBytes());
			Utils.int64ToByteStreamLE(time, bos);
			Utils.int64ToByteStreamLE(lastMiningRewardBlock, bos);
			byte[] blockTypeName = (blockType != null ? blockType : BlockType.BLOCKTYPE_TRANSFER).name()
					.getBytes("UTF-8");
			bos.write(new VarInt(blockTypeName.length).encode());
			bos.write(blockTypeName);
			Utils.int64ToByteStreamLE(height, bos);
			// Include proposerKeyBundle (data, no circular dependency).
			// proposerSignatureBundle is EXCLUDED — the signature cannot sign itself.
			if (version > NetworkParameters.BLOCK_VERSION_GENESIS) {
				writeNullableBytes(bos, proposerKeyBundle);
			}
			return Sha256Hash.hashTwice(bos.toByteArray());
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
	}

	/**
	 * Checks the block contents formally
	 *
	 * @throws VerificationException if there was an error verifying the block.
	 */
	public void verifyTransactions() throws VerificationException {
		// Now we need to check that the body of the block actually matches the
		// headers. The network won't generate
		// an invalid block, but if we didn't validate this then an untrusted
		// man-in-the-middle could obtain the next
		// valid block from the network and simply replace the transactions in
		// it with their own fictional
		// transactions that reference spent or non-existant inputs.
		if (this.getOptimalEncodingMessageSize() > getMaxBlockSize())
			throw new LargerThanMaxBlockSize();
		checkMerkleRoot();
		checkSigOps();
		if (transactions == null)
			return;
		// VAL-1 (review 2026-12-05): the merkle tree duplicates an odd last
		// leaf, so [t1..t5] and [t1..t5,t5] share a hash, and the tx list is not
		// part of the header. Reject duplicate transaction hashes so no block can
		// have a same-hash twin with different content (CVE-2012-2459), and
		// reject an outpoint spent twice inside one block.
		java.util.Set<Sha256Hash> txHashes = new java.util.HashSet<>();
		java.util.Set<TransactionOutPoint> spentHere = new java.util.HashSet<>();
		for (Transaction transaction : transactions) {
			if (!allowCoinbaseTransaction() && transaction.isCoinBase()) {
				throw new CoinbaseDisallowedException();
			}
			if (!txHashes.add(transaction.getHash())) {
				throw new VerificationException("duplicate transaction hash "
						+ transaction.getHashAsString());
			}
			if (!transaction.isCoinBase()) {
				for (TransactionInput input : transaction.getInputs()) {
					if (!spentHere.add(input.getOutpoint())) {
						throw new VerificationException(
								"outpoint spent twice in one block " + input.getOutpoint());
					}
				}
			}
			transaction.verify();
		}
	}

	private int getMaxBlockSize() {
		return blockType.getMaxBlockSize();
	}

	/**
	 * Verifies both the header and that the transactions hash to the merkle root.
	 *
	 */
	public void verify() throws VerificationException {
		verifyHeader();
		verifyTransactions();
	}

	@Override
	public boolean equals(Object o) {
		if (this == o)
			return true;
		if (o == null || getClass() != o.getClass())
			return false;
		return getHash().equals(((Block) o).getHash());
	}

	@Override
	public int hashCode() {
		return getHash().hashCode();
	}

	/**
	 * Returns the merkle root in big endian form, calculating it from transactions
	 * if necessary.
	 */
	public Sha256Hash getMerkleRoot() {
		if (merkleRoot == null) {
			unCacheHeader();
			merkleRoot = calculateMerkleRoot();
		}
		return merkleRoot;
	}

	/** Declared header merkle root, or null before serialization computed it. */
	public Sha256Hash declaredMerkleRoot() {
		return merkleRoot;
	}

	/** Merkle root recomputed from the current transaction bodies (witness-inclusive). */
	public Sha256Hash computedMerkleRoot() {
		return calculateMerkleRoot();
	}

	/** Exists only for unit testing. */
	void setMerkleRoot(Sha256Hash value) {
		unCacheHeader();
		merkleRoot = value;
		hash = null;
	}

	/**
	 * Adds a transaction to this block. The nonce and merkle root are invalid after
	 * this.
	 */
	public void addTransaction(Transaction t) {
		unCacheTransactions();
		if (transactions == null) {
			transactions = new ArrayList<>();
		}
		t.setParent(this);
		// cui
		transactions.add(t);
		adjustLength(transactions.size(), t.length);
		// Force a recalculation next time the values are needed.
		merkleRoot = null;
		hash = null;
	}

	/**
	 * Invalidates the cached hash of EVERY transaction in this block and the
	 * block-level merkle root, forcing recomputation from current field values
	 * at next serialization. Called by batch-block assembly before persisting:
	 * mempool tx objects may carry hashes cached before later mutations, which
	 * otherwise get baked into the merkle tree and make the persisted block
	 * unverifiable for peers (MerkleRootMismatchException on sync).
	 */
	public void invalidateTransactionHashes() {
		if (transactions != null) {
			for (Transaction t : transactions) {
				t.resetHash();
			}
		}
		merkleRoot = null;
		hash = null;
	}

	/**
	 * Returns the version of the block data structure as defined by the Bitcoin
	 * protocol.
	 */
	public long getVersion() {
		return version;
	}

	/**
	 * Returns the hash of the previous trunk block in the chain, as defined by the
	 * block header.
	 */
	public Sha256Hash getPrevBlockHash() {
		return prevBlockHash;
	}

	public void setPrevBlockHash(Sha256Hash prevBlockHash) {
		unCacheHeader();
		this.prevBlockHash = prevBlockHash;
		this.hash = null;
	}

	/**
	 * Returns the hash of the previous branch block in the chain, as defined by the
	 * block header.
	 */
	public Sha256Hash getPrevBranchBlockHash() {
		return prevBranchBlockHash;
	}

	public void setPrevBranchBlockHash(Sha256Hash prevBranchBlockHash) {
		unCacheHeader();
		this.prevBranchBlockHash = prevBranchBlockHash;
		this.hash = null;
	}

	/**
	 * Returns the time at which the block was solved and broadcast, according to
	 * the clock of the solving node. This is measured in seconds since the UNIX
	 * epoch (midnight Jan 1st 1970).
	 */
	public long getTimeSeconds() {
		return time;
	}

	/**
	 * Returns the time at which the block was solved and broadcast, according to
	 * the clock of the solving node.
	 */
	public Date getTime() {
		return new Date(getTimeSeconds() * 1000);
	}

	public void setTime(long time) {
		unCacheHeader();
		this.time = time;
		this.hash = null;
	}

	/**
	 * Returns an immutable list of transactions held in this block, or null if this
	 * object represents just a header.
	 */
	// return new List<> to avoid check null @Nullable
	public List<Transaction> getTransactions() {
		return transactions == null ? new ArrayList<>() : ImmutableList.copyOf(transactions);
	}

	// ///////////////////////////////////////////////////////////////////////////////////////////////
	// Unit testing related methods.

	// Used to make transactions unique.
	private static int txCounter;

	public void addCoinbaseTransaction(byte[] pubKeyTo, Coin value, TokenInfo tokenInfo, MemoInfo memoInfo) {
		unCacheTransactions();
		transactions = new ArrayList<>();

		Transaction coinbase = new Transaction(params);
		if (tokenInfo != null) {
			coinbase.setDataClassName(DataClassName.TOKEN.name());
			byte[] buf = tokenInfo.toByteArray();
			coinbase.setData(buf);
		}
		coinbase.setMemo(memoInfo);
		// coinbase.tokenid = value.tokenid;
		final ScriptBuilder inputBuilder = new ScriptBuilder();

		inputBuilder.data(new byte[] { (byte) txCounter, (byte) (txCounter++ >> 8) });

		// A real coinbase transaction has some stuff in the scriptSig like the
		// extraNonce and difficulty. The
		// transactions are distinguished by every TX output going to a
		// different key.
		//
		// Here we will do things a bit differently so a new address isn't
		// needed every time. We'll put a simple
		// counter in the scriptSig so every transaction has a different hash.
		coinbase.addInput(TransactionInput.fromScriptBytes(params, coinbase, inputBuilder.build().getProgram()));
		if (tokenInfo == null) {
			coinbase.addOutput(new TransactionOutput(params, coinbase, value,
					ScriptBuilder.createOutputScript(PQKey.fromPublicOnly(pubKeyTo)).getProgram()));
		} else {

			if (tokenInfo.getToken() == null || tokenInfo.getToken().getSignnumber() == 0) {
				coinbase.addOutput(new TransactionOutput(params, coinbase, value,
						ScriptBuilder.createOutputScript(PQKey.fromPublicOnly(pubKeyTo)).getProgram()));

			} else {

				List<PQKey> keys = new ArrayList<>();
				for (MultiSignAddress multiSignAddress : tokenInfo.getMultiSignAddresses()) {
					if (multiSignAddress.getTokenHolder() == 1) {
						PQKey ecKey = PQKey.fromPublicOnly(Utils.HEX.decode(multiSignAddress.getPubKeyHex()));
						keys.add(ecKey);
					}
				}
				// TODO m:n signs
				if (keys.size() <= 1) {
					coinbase.addOutput(new TransactionOutput(params, coinbase, value,
							ScriptBuilder.createOutputScript(PQKey.fromPublicOnly(pubKeyTo)).getProgram()));
				} else {
					int n = keys.size();
					Script scriptPubKey = ScriptBuilder.createMultiSigOutputScript(n, keys);
					coinbase.addOutput(new TransactionOutput(params, coinbase, value, scriptPubKey.getProgram()));
				}
			}
		}
		transactions.add(coinbase);
		coinbase.setParent(this);
		coinbase.length = coinbase.unsafeBitcoinSerialize().length;
		adjustLength(transactions.size(), coinbase.length);
	}

	public boolean allowCoinbaseTransaction() {
		return blockType.allowCoinbaseTransaction();
	}

	/**
	 * Return whether this block contains any transactions.
	 * 
	 * @return true if the block contains transactions, false otherwise (is purely a
	 *         header).
	 */
	public boolean hasTransactions() {
		return this.transactions != null && !this.transactions.isEmpty();
	}

	public BlockType getBlockType() {
		return blockType;
	}

	@Nullable
	public byte[] getProposerKeyBundle() { return proposerKeyBundle; }

	public void setProposerKeyBundle(@Nullable byte[] proposerKeyBundle) {
		this.proposerKeyBundle = proposerKeyBundle;
	}

	@Nullable
	public byte[] getProposerSignatureBundle() { return proposerSignatureBundle; }

	public void setProposerSignatureBundle(@Nullable byte[] proposerSignatureBundle) {
		this.proposerSignatureBundle = proposerSignatureBundle;
	}

	public void setBlockType(long blocktype) {
		blockType = BlockType.values()[(int) blocktype];
		setBlockType(blockType);
	}

	public void setBlockType(BlockType blocktype) {
		unCacheHeader();
		this.blockType = blocktype;
		this.hash = null;
	}

	public long getLastMiningRewardBlock() {
		return lastMiningRewardBlock;
	}

	public void setLastMiningRewardBlock(long lastMiningRewardBlock) {
		this.lastMiningRewardBlock = lastMiningRewardBlock;
	}

	public long getHeight() {
		return height;
	}

	public void setHeight(long height) {
		unCacheHeader();
		this.height = height;
		this.hash = null;

	}

}
