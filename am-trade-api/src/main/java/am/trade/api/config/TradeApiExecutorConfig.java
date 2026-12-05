package am.trade.api.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * Lifecycle-managed bounded executors for parallel enrichment I/O so worker pools
 * shut down cleanly on Spring context close instead of leaking across refreshes.
 */
@Configuration
public class TradeApiExecutorConfig {

    @Bean(name = "tradeHistoricalCloseExecutor")
    public ThreadPoolTaskExecutor tradeHistoricalCloseExecutor() {
        return createBoundedExecutor(6, 6, 128, "trade-hist-close-");
    }

    @Bean(name = "mfCatalogSearchExecutor")
    public ThreadPoolTaskExecutor mfCatalogSearchExecutor() {
        return createBoundedExecutor(4, 4, 256, "mf-nav-search-");
    }

    private static ThreadPoolTaskExecutor createBoundedExecutor(
            int corePoolSize, int maxPoolSize, int queueCapacity, String prefix) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(corePoolSize);
        executor.setMaxPoolSize(maxPoolSize);
        executor.setQueueCapacity(queueCapacity);
        executor.setThreadNamePrefix(prefix);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(5);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.initialize();
        return executor;
    }
}
