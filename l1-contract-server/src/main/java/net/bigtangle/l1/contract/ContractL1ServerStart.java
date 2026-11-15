package net.bigtangle.l1.contract;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * L1-contract server node. Provides the REST API for contract operations
 * on the contract sub-chain. chainId = {@code "contract"}.
 *
 * <p>The generic L1 shell (schedule, store helpers, dispatcher base) comes
 * from {@code l1-order-server}; its order/prediction-specific beans and its
 * {@code NetworkParameters} configuration are excluded here.
 */
@SpringBootApplication
@ComponentScan(basePackages = { "net.bigtangle" }, excludeFilters = {
		@ComponentScan.Filter(type = FilterType.REGEX,
				pattern = "net\\.bigtangle\\.l1\\.(order|ordermatch|prediction)\\..*"),
		@ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE,
				classes = { net.bigtangle.server.service.schedule.ScheduleAVGPriceService.class,
						net.bigtangle.layer1.service.AVGPriceService.class,
						net.bigtangle.layer1.service.OrderdataService.class,
						net.bigtangle.layer1.service.OrderTickerService.class,
						net.bigtangle.layer1.service.SecurityQueryService.class }) })
@EnableScheduling
public class ContractL1ServerStart {

    public static void main(String[] args) {
        SpringApplication springApplication = new SpringApplication(ContractL1ServerStart.class);
        springApplication.run(args);
    }
}
