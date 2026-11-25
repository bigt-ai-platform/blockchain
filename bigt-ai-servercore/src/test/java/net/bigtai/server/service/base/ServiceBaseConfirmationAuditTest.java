package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.junit.jupiter.api.Test;

import net.bigtai.core.TokensumsMap;
import net.bigtai.store.BlockStoreInterface;

class ServiceBaseConfirmationAuditTest {

    @Test
    void tokenAuditRunsOnlyAtTrace() {
        Logger logger = (Logger) LogManager.getLogger(ServiceBaseConfirmation.class);
        Level originalLevel = logger.getLevel();
        int[] auditCalls = { 0 };
        ServiceBaseConfirmation confirmation = new ServiceVerifyReward(null, null, null, null) {
            @Override
            public TokensumsMap checkToken(BlockStoreInterface store) {
                auditCalls[0]++;
                return new TokensumsMap();
            }
        };
        try {
            logger.setLevel(Level.DEBUG);
            confirmation.checkSum(null);
            assertEquals(0, auditCalls[0]);

            logger.setLevel(Level.TRACE);
            confirmation.checkSum(null);
            assertEquals(1, auditCalls[0]);
        } finally {
            logger.setLevel(originalLevel);
        }
    }
}