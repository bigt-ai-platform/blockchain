package net.bigtai.notify;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import net.bigtai.params.NetworkParameters;

/**
 * Wires the notifier only when {@code notify.enabled=true}.
 *
 * <p>This is the safety interlock: the payment/order/NFT chain servers
 * component-scan {@code net.bigtai}, so this configuration is on their
 * classpath too. With the property absent it does not create a single bean —
 * no scanner, no outbound HTTP, no controller.
 */
@Configuration
@ConditionalOnProperty(name = "notify.enabled", havingValue = "true")
@EnableConfigurationProperties(NotifyProperties.class)
public class NotificationAutoConfiguration {

    @Bean
    public NotificationStore notificationStore(@Qualifier("dataSource") DataSource dataSource,
            NotifyProperties props) {
        return new NotificationStore(dataSource, props.isCreateTables());
    }

    @Bean
    public FinalityOracle finalityOracle(@Qualifier("dataSource") DataSource dataSource, NotifyProperties props) {
        return new FinalityOracle(dataSource, props.getFinalityCacheMs());
    }

    @Bean
    public WebhookSigner webhookSigner(NotifyProperties props) {
        if (props.isRequireSignature()
                && (props.getHmacMasterKey() == null || props.getHmacMasterKey().isBlank())) {
            throw new IllegalArgumentException(
                    "notify.hmac-master-key is required when notify.require-signature=true");
        }
        return new WebhookSigner(props.getHmacMasterKey(), props.isRequireSignature());
    }

    @Bean
    public SsrfGuard ssrfGuard(NotifyProperties props) {
        return new SsrfGuard(props.isAllowHttpCallbacks(), props.isAllowPrivateNetworks());
    }

    @Bean
    public WebhookSender webhookSender(NotifyProperties props, SsrfGuard ssrfGuard, WebhookSigner signer) {
        return new WebhookSender(props, ssrfGuard, signer);
    }

    @Bean
    public NotificationScanner notificationScanner(NotificationStore store, FinalityOracle finality,
            NotifyProperties props) {
        return new NotificationScanner(store, finality, props);
    }

    @Bean
    public NotificationDispatcher notificationDispatcher(NotificationStore store, WebhookSender sender,
            WebhookSigner signer, SsrfGuard ssrfGuard, NotifyProperties props) {
        return new NotificationDispatcher(store, sender, signer, ssrfGuard, props);
    }

    @Bean
    public NotificationRegistrationService notificationRegistrationService(NotificationStore store,
            FinalityOracle finality, NotifyProperties props, WebhookSigner signer, SsrfGuard ssrfGuard,
            NetworkParameters networkParameters) {
        return new NotificationRegistrationService(store, finality, props, signer, ssrfGuard, networkParameters);
    }
}
