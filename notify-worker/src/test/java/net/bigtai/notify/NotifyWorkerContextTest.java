package net.bigtai.notify;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * Boots the worker with an in-memory PostgreSQL-mode database. Proves the
 * conditional wiring (enabled), table creation, controller registration and
 * that the notifier does not require the consensus stack to start.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:notifyworker;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "notify.enabled=true",
        "notify.hmac-master-key=worker-test-master-key",
        "notify.require-signature=true",
        "notify.create-tables=true",
        "notify.poll-interval-ms=60000",
        "notify.net=Test",
        "notify.chain=PAYMENT"
})
public class NotifyWorkerContextTest {

    @Autowired
    private NotificationStore store;

    @Autowired
    private NotificationController controller;

    @Autowired
    private FinalityOracle finality;

    @Test
    public void contextLoadsWithNotifierBeans() {
        assertNotNull(store);
        assertNotNull(controller);
        assertNotNull(finality);
    }
}
