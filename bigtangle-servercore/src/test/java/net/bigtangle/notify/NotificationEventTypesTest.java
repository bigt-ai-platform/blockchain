package net.bigtangle.notify;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class NotificationEventTypesTest {

    @Test
    void txSubscriptionsAcceptChainLifecycleEvents() {
        assertTrue(NotificationRegistrationService.supportsTxEvent("payment.finalized"));
        assertTrue(NotificationRegistrationService.supportsTxEvent("order.finalized"));
        assertTrue(NotificationRegistrationService.supportsTxEvent("p2p.finalized"));
        assertTrue(NotificationRegistrationService.supportsTxEvent("prediction.finalized"));
        assertFalse(NotificationRegistrationService.supportsTxEvent("unknown.finalized"));
    }

    @Test
    void addressSubscriptionsRemainPaymentOnly() {
        assertTrue(NotificationRegistrationService.supportsAddressEvent("payment.finalized"));
        assertFalse(NotificationRegistrationService.supportsAddressEvent("order.finalized"));
        assertFalse(NotificationRegistrationService.supportsAddressEvent("p2p.finalized"));
        assertFalse(NotificationRegistrationService.supportsAddressEvent("prediction.finalized"));
    }
}
