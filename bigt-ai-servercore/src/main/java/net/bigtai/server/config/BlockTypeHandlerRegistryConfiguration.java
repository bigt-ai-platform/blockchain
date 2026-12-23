package net.bigtai.server.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry;

/**
 * One handler registry per Spring application context. Layer handler
 * configurations register into this bean instead of a process-wide table, so
 * two contexts in one JVM (tests, multi-layer runtimes) cannot select each
 * other's handlers even when they share a chain id or the same
 * {@code NetworkParameters} bean.
 */
@Configuration
public class BlockTypeHandlerRegistryConfiguration {

	@Bean
	public BlockTypeHandlerRegistry blockTypeHandlerRegistry() {
		return new BlockTypeHandlerRegistry();
	}
}
