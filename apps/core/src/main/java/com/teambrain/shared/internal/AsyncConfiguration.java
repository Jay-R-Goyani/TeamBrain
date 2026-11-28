package com.teambrain.shared.internal;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;

/*
 * Executor for @Async work, e.g. the event externalization to Kafka. Without it, Spring falls
 * back to the only TaskExecutor it can find, which is the scheduler's single thread, so outbox
 * sends would queue behind connector scheduling. Spring picks this one because of its name.
 */
@Configuration(proxyBeanMethods = false)
class AsyncConfiguration {

    @Bean(name = "taskExecutor")
    SimpleAsyncTaskExecutor taskExecutor() {
        var executor = new SimpleAsyncTaskExecutor("async-");
        executor.setVirtualThreads(true);
        // stop accepting work on shutdown instead of starting listeners against a closing database
        executor.setTaskTerminationTimeout(5_000);
        return executor;
    }
}
