package net.bigtangle.notify;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Standalone payment notification worker.
 *
 * <p>Scans only {@code net.bigtangle.notify}: it intentionally does not boot the
 * consensus stack (no CasperService, no Kafka, no block ingestion, no chain RPC
 * dispatcher). It needs read access to the chain tables
 * ({@code outputs}, {@code blocks}, {@code txreward}, {@code pos_state},
 * {@code transactionstatus}) and write access to {@code notification_*}.
 *
 * <p>Run one instance per chain DB (L0 and L1-payment) with
 * {@code NOTIFY_CHAIN} / {@code DB_NAME} pointing at that chain.
 */
@SpringBootApplication(scanBasePackages = "net.bigtangle.notify")
@EnableScheduling
public class NotifyWorkerStart {

    public static void main(String[] args) {
        SpringApplication.run(NotifyWorkerStart.class, args);
    }
}
