package com.teambrain.shared.internal;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;

/*
 * Executor for @Async work: event listeners (@ApplicationModuleListener, e.g. the index queue)
 * and the event externalization to Kafka. Without it, Spring falls back to the only TaskExecutor
 * it can find, which is the scheduler's, so outbox sends would queue behind connector scheduling.
 * Spring picks this one because of its name.
 *
 * Each task needs a database connection, and a sync can publish thousands of events in a burst,
 * so at most max-concurrency of them run at once; the rest wait for a slot (the caller blocks,
 * which slows the burst down to what the pool can take). Keep it well under the connection pool.
 */
@Configuration(proxyBeanMethods = false)
class AsyncConfiguration {

    @Bean(name = "taskExecutor")
    SimpleAsyncTaskExecutor taskExecutor(@Value("${teambrain.async.max-concurrency:8}") int maxConcurrency) {
        var executor = new SimpleAsyncTaskExecutor("async-");
        executor.setVirtualThreads(true);
        executor.setConcurrencyLimit(Math.max(1, maxConcurrency));
        // stop accepting work on shutdown instead of starting listeners against a closing database
        executor.setTaskTerminationTimeout(5_000);
        return executor;
    }
}
