package net.bigtai.l1.order.security;

import java.math.BigInteger;

import net.bigtai.core.SecurityProfile;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.TokenInfo;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException.InvalidTransactionDataException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.handler.TokenCreationPolicy;
import net.bigtai.store.BlockStoreInterface;

/**
 * L1-order policy for equity/bond token creation. Security tokens are only
 * valid on a chain whose allow-set includes the typed security blocks, and the
 * issued amount must stay within the authorized shares/principal.
 */
public class SecurityTokenPolicy implements TokenCreationPolicy {

    @Override
    public SolidityState validate(TokenInfo token, NetworkParameters networkParameters, BlockStoreInterface store,
            boolean throwExceptions) throws BlockStoreException {
        if (!SecurityProfile.securityCreationAllowed(networkParameters, token.getToken())
                || !SecurityProfile.isValidProfile(token.getToken())) {
            if (throwExceptions) {
                throw new InvalidTransactionDataException(
                        "Security token requires a chain/profile that supports security actions");
            }
            return SolidityState.getFailState();
        }
        if (!SecurityProfile.isSecurityToken(token.getToken()) || store == null) {
            return SolidityState.getSuccessState();
        }
        // H-C: the cap binds CUMULATIVE issuance along the issuance chain, read
        // from the immutable prevblockhash links (each earlier issuance is a
        // required block). Summing this node's confirmed unspent outputs made
        // the verdict depend on when the node validated, and let a reissue
        // slip past the cap while its predecessor was unconfirmed or after
        // supply moved into escrow. A reissue may not raise the charter's
        // authorized amount either: the index-0 issuance's cap still binds.
        Token current = token.getToken();
        BigInteger authorized = SecurityProfile.authorizedAmount(current);
        BigInteger issued = current.getAmount() == null ? BigInteger.ZERO : current.getAmount();
        Sha256Hash prev = current.getPrevblockhash();
        long expectedIndex = current.getTokenindex() - 1;
        while (prev != null && !Sha256Hash.ZERO_HASH.equals(prev)) {
            Token earlier = store.getTokenByBlockHash(prev);
            if (earlier == null) {
                return SolidityState.from(prev, true);
            }
            if (expectedIndex < 0 || earlier.getTokenindex() != expectedIndex
                    || !current.getTokenid().equals(earlier.getTokenid())) {
                if (throwExceptions) {
                    throw new InvalidTransactionDataException("Security issuance chain is malformed");
                }
                return SolidityState.getFailState();
            }
            issued = issued.add(earlier.getAmount() == null ? BigInteger.ZERO : earlier.getAmount());
            if (earlier.getTokenindex() == 0) {
                BigInteger charter = SecurityProfile.authorizedAmount(earlier);
                authorized = authorized == null || charter == null ? null : authorized.min(charter);
            }
            prev = earlier.getPrevblockhash();
            expectedIndex--;
        }
        if (authorized == null || issued.compareTo(authorized) > 0) {
            if (throwExceptions) {
                throw new InvalidTransactionDataException("Security issuance exceeds authorized amount");
            }
            return SolidityState.getFailState();
        }
        return SolidityState.getSuccessState();
    }
}
