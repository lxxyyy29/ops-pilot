package com.opspilot;

import com.opspilot.common.trace.TraceContext;
import com.opspilot.config.ExecutorConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * JVM 线程池物理隔离验证（纯单元测试，无需外部中间件）：
 * 塞满 simulatorBizExecutor（4 线程 + 20 队列 = 24 任务）触发拒绝时，
 * investigationExecutor 仍能毫秒级正常执行且透传 MDC traceId / ticketId。
 */
class ExecutorIsolationTest {

    @AfterEach
    void tearDown() {
        TraceContext.clear();
    }

    @Test
    void shouldIsolateInvestigationExecutorWhenSimulatorExecutorIsSaturated() throws Exception {
        ExecutorConfig config = new ExecutorConfig();
        ThreadPoolTaskExecutor investigationExecutor = config.investigationExecutor();
        ThreadPoolTaskExecutor simulatorBizExecutor = config.simulatorBizExecutor();

        CountDownLatch releaseBlockers = new CountDownLatch(1);
        CountDownLatch workersOccupied = new CountDownLatch(4);

        try {
            // 1. 塞满 simulatorBizExecutor：4 个运行中 + 20 个排队 = 24 个任务
            for (int i = 0; i < 24; i++) {
                simulatorBizExecutor.execute(() -> {
                    workersOccupied.countDown();
                    try {
                        releaseBlockers.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            assertThat(workersOccupied.await(3, TimeUnit.SECONDS)).isTrue();

            // 2. 第 25 个靶场任务必须立即被拒绝（AbortPolicy）
            assertThatThrownBy(() -> simulatorBizExecutor.execute(() -> {}))
                    .isInstanceOf(TaskRejectedException.class);

            // 3. 与此同时，控制面 investigationExecutor 毫秒级响应且完整透传 MDC
            TraceContext.set("trace-iso-888", 888L, "OPS-20261215-0888");
            long t0 = System.nanoTime();
            Future<String> invResult = investigationExecutor.submit(() ->
                    Thread.currentThread().getName() + "|"
                            + MDC.get(TraceContext.MDC_TRACE_ID) + "|"
                            + MDC.get(TraceContext.MDC_TICKET_ID)
            );
            String actual = invResult.get(2, TimeUnit.SECONDS);
            long rtMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

            assertThat(actual).startsWith("ops-inv-");
            assertThat(actual).endsWith("|trace-iso-888|888");
            assertThat(rtMs).isLessThan(100);
        } finally {
            releaseBlockers.countDown();
            simulatorBizExecutor.shutdown();
            investigationExecutor.shutdown();
        }
    }
}
