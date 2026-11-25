package net.bigtai.l1.order.security;

import java.math.BigInteger;

import net.bigtai.core.SecurityProfile;
import net.bigtai.core.TokenInfo;
import net.bigtai.core.UTXO;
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
        BigInteger authorized = SecurityProfile.authorizedAmount(token.getToken());
        BigInteger existing = BigInteger.ZERO;
        try {
            for (UTXO utxo : store.getOpenAllOutputs(token.getToken().getTokenid())) {
                if (utxo != null && utxo.getValue() != null) {
                    existing = existing.add(utxo.getValue().getValue());
                }
            }
        } catch (Exception e) {
            if (throwExceptions) {
                throw new InvalidTransactionDataException("Cannot compute security supply");
            }
            return SolidityState.getFailState();
        }
        if (authorized == null || existing.add(token.getToken().getAmount()).compareTo(authorized) > 0) {
            if (throwExceptions) {
                throw new InvalidTransactionDataException("Security issuance exceeds authorized amount");
            }
            return SolidityState.getFailState();
        }
        return SolidityState.getSuccessState();
    }
}
