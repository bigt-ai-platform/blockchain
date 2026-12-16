package net.bigtai.exception;

/**
 * A deterministic, intrinsic consensus-invalid verdict on a block.
 *
 * <p>{@link BlockStoreException} is also the checked signature used by store
 * reads and writes; those failures are transient/retryable and must not be
 * recorded as a verdict on the block. Validation sites that reject a block for
 * an intrinsic rule failure throw this explicit subtype so failure
 * classification can distinguish a block verdict from store I/O.
 */
public class BlockInvalidException extends BlockStoreException {

    private static final long serialVersionUID = 1L;

    public BlockInvalidException(String message) {
        super(message);
    }

    public BlockInvalidException(Throwable t) {
        super(t);
    }

    public BlockInvalidException(String message, Throwable t) {
        super(message, t);
    }
}
