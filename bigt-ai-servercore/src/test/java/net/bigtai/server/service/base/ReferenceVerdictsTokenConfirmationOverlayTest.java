package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.store.BlockStoreInterface;

/**
 * M-1 residual (2026-12-23 re-review): a token row's local {@code confirmed}
 * flag is not a branch fact. Even when the issuance block bytes are absent
 * (pruned or locally indexed only), the effects overlay must clear it for every
 * token block that is not confirmed on the branch.
 */
public class ReferenceVerdictsTokenConfirmationOverlayTest {

    @Test
    public void localConfirmedTokenWithMissingIssuanceBlockIsNotBranchConfirmed() throws Exception {
        Sha256Hash tokenBlock = Sha256Hash.of("missing-issuance-block".getBytes(StandardCharsets.UTF_8));

        BlockStoreInterface raw = mock(BlockStoreInterface.class);
        when(raw.getTokenID("tok")).thenAnswer(inv -> new ArrayList<>(List.of(token(tokenBlock))));
        when(raw.getTokenByBlockHash(tokenBlock)).thenAnswer(inv -> token(tokenBlock));
        when(raw.get(tokenBlock)).thenReturn(null);

        BlockStoreInterface overlay = overlay(raw, 10L);

        List<Token> rows = overlay.getTokenID("tok");
        assertFalse(rows.get(0).isConfirmed(),
                "a token row whose issuance block is not on the branch is not confirmed");
        assertFalse(overlay.getTokenAnyConfirmed("tok", 0L),
                "getTokenAnyConfirmed must use branch confirmation, not the local column");
        assertFalse(overlay.getTokenByBlockHash(tokenBlock).isConfirmed(),
                "getTokenByBlockHash must clear the node-local confirmation flag");
    }

    private static Token token(Sha256Hash blockHash) {
        Token token = new Token();
        token.setTokenid("tok");
        token.setTokenindex(0L);
        token.setBlockHash(blockHash);
        token.setConfirmed(true);
        return token;
    }

    private static BlockStoreInterface overlay(BlockStoreInterface raw, long chainlength) throws Exception {
        Class<?> effectsType = Class.forName(
                "net.bigtai.server.service.base.ReferenceVerdicts$Effects");
        Constructor<?> ctor = effectsType.getDeclaredConstructor(long.class);
        ctor.setAccessible(true);
        Object effects = ctor.newInstance(chainlength);
        Method method = ReferenceVerdicts.class.getDeclaredMethod(
                "effectiveStore", BlockStoreInterface.class, effectsType);
        method.setAccessible(true);
        return (BlockStoreInterface) method.invoke(null, raw, effects);
    }
}
