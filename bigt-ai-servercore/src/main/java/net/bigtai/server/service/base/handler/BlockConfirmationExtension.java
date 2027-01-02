package net.bigtai.server.service.base.handler;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.store.BlockStoreInterface;

/**
 * Chain-agnostic per-block confirmation extension.
 *
 * <p>Order and contract state hangs off dedicated block types
 * ({@code ORDEREXECUTE}/{@code CONTRACTEXECUTE}), which is why
 * {@link OrderConfirmationExtension} and {@link ContractExecutionExtension} are
 * dispatched from those arms of the confirmation switch. State that is derived
 * from the <em>transaction data</em> of an ordinary block (a UserData record
 * carried by a TRANSFER block, for example) has no such arm, and adding a
 * module-specific arm to the core switch is not allowed.</p>
 *
 * <p>An implementation registered here is called once per block that the
 * confirmation service confirms (or unconfirms), independent of the block type,
 * so the module owns its own state machine, its own schema and its own
 * idempotency. The core only guarantees:</p>
 * <ul>
 *   <li>{@link #checkPreConfirm} runs before the block is confirmed and a
 *       {@code false} verdict vetoes the block (the same disposition as a
 *       {@code BlockTypeHandler} pre-confirm veto), so a module's validation is
 *       consensus-enforced on every node rather than only at mempool
 *       admission;</li>
 *   <li>{@link #confirmBlock} runs once per confirmed block with the block's
 *       chainlength, and once with {@code confirmation=false} when the block is
 *       unconfirmed (branch unwind), so the module can undo its own effect;</li>
 *   <li>the call order across blocks is the confirmation order, so a module can
 *       treat the confirmed chain prefix as its input.</li>
 * </ul>
 *
 * <p>Implementations must be idempotent for a given block (the confirmation
 * service may re-confirm a block after a restart) and must not mutate state for
 * a block that {@link #checkPreConfirm} would veto.</p>
 */
public interface BlockConfirmationExtension {

    /**
     * Validates a block before it is confirmed. Returning {@code false} vetoes
     * the block. The default accepts every block.
     */
    default boolean checkPreConfirm(ServiceBaseConfirmation base, BlockWrap block, long chainlength,
            BlockStoreInterface store) throws BlockStoreException {
        return true;
    }

    /**
     * Applies ({@code confirmation=true}) or unwinds ({@code confirmation=false})
     * this block's effect.
     */
    void confirmBlock(ServiceBaseConfirmation base, BlockWrap block, boolean confirmation,
            long chainlength, BlockStoreInterface store) throws BlockStoreException;
}
