package net.bigtai.bridge.schedule;

import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import net.bigtai.params.NetworkParameters;

/**
 * Dedicated single-flight executor for L1 bridge polling (anchor watch, anchor
 * post, peg-in watch). A hanging L0 endpoint must never occupy Spring's shared
 * {@code @Scheduled} thread, because slot ticks and fork-choice sync run there.
 *
 * <p>The bridge module is also loaded by L0 nodes. On L0 the bean is a
 * synchronous executor, so L0 scheduling behaviour is unchanged; only L1
 * polling is dispatched asynchronously. The worker is one daemon thread with a
 * single-slot latest-wins queue, so bridge polls can never overlap or pile up
 * behind a slow endpoint.</p>
 */
@Configuration
public class BridgePollExecutorConfiguration {

    private static final Logger log = LoggerFactory.getLogger(BridgePollExecutorConfiguration.class);

    @Bean(name = "bridgePollExecutor")
    public java.util.concurrent.Executor bridgePollExecutor(
            ObjectProvider<NetworkParameters> networkParametersProvider) {
        NetworkParameters parameters = networkParametersProvider.getIfAvailable();
        if (isLayer0Node(parameters)) {
            return new SyncTaskExecutor();
        }
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(1);
        executor.setThreadNamePrefix("bridge-poll-");
        executor.setRejectedExecutionHandler((runnable, pool) -> {
            // Latest-wins: drop a stale queued poll and keep the newest one.
            pool.getQueue().poll();
            if (!pool.getQueue().offer(runnable)) {
                log.warn("bridgePollExecutor dropped a bridge poll (previous poll still running)");
            }
        });
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.setThreadFactory(new ThreadFactory() {
            private final AtomicInteger counter = new AtomicInteger(0);

            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "bridge-poll-" + counter.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            }
        });
        executor.initialize();
        return executor;
    }

    private static boolean isLayer0Node(NetworkParameters parameters) {
        if (parameters == null) {
            return false;
        }
        return parameters instanceof net.bigtai.layer0.params.Layer0Params
                || parameters instanceof net.bigtai.layer0.params.Layer0TestParams;
    }
}
