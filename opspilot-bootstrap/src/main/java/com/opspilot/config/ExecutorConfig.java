package com.opspilot.config;

import com.opspilot.common.trace.TraceTaskDecorator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 控制面与数据面 JVM 线程池物理隔离配置（对齐设计基线 §9.1）：
 * 1. investigationExecutor：平台排障并发取证专用，挂载 TraceTaskDecorator 透传 MDC
 * 2. simulatorBizExecutor：故障靶场模拟业务专用，有界队列=20 + AbortPolicy，
 *    允许被人为塞满触发拒绝，绝不影响平台排障线程池与 Tomcat 请求线程
 */
@Configuration
public class ExecutorConfig {

    @Bean(name = "investigationExecutor")
    public ThreadPoolTaskExecutor investigationExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(32);
        executor.setKeepAliveSeconds(60);
        executor.setThreadNamePrefix("ops-inv-");
        executor.setTaskDecorator(new TraceTaskDecorator());
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(15);
        executor.initialize();
        return executor;
    }

    @Bean(name = "simulatorBizExecutor")
    public ThreadPoolTaskExecutor simulatorBizExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(20);
        executor.setKeepAliveSeconds(30);
        executor.setThreadNamePrefix("sim-biz-");
        // 靶场队列满直接抛 RejectedExecutionException，真实制造 APP 域拒绝故障
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.initialize();
        return executor;
    }
}
