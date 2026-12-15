package com.opspilot.common.trace;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class TraceContextPropagationTest {

    @AfterEach
    void tearDown() {
        TraceContext.clear();
    }

    @Test
    void shouldPropagateMdcAcrossAsyncThreadsAndPreventPoolPollution() throws Exception {
        // 故意用单线程池(max=1)，强制复用同一条工作线程，验证不会串日志
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(10);
        executor.setThreadNamePrefix("test-trace-");
        executor.setTaskDecorator(new TraceTaskDecorator());
        executor.initialize();

        try {
            // 1. 工单 A 设置上下文，提交异步任务
            TraceContext.set("trace-aaa-001", 1001L, "OPS-20261215-0001");
            Future<String> workerResultA = executor.submit(() ->
                    MDC.get(TraceContext.MDC_TRACE_ID) + "|"
                            + MDC.get(TraceContext.MDC_TICKET_ID) + "|"
                            + TraceContext.getTicketNo()
            );
            assertThat(workerResultA.get(5, TimeUnit.SECONDS))
                    .isEqualTo("trace-aaa-001|1001|OPS-20261215-0001");

            // 2. 清空主线程上下文后，再向同一条复用的工作线程提交无上下文任务，确认 MDC 已被 finally 清理干净
            TraceContext.clear();
            Future<String> cleanWorkerResult = executor.submit(() ->
                    String.valueOf(MDC.get(TraceContext.MDC_TRACE_ID)) + "|"
                            + String.valueOf(MDC.get(TraceContext.MDC_TICKET_ID)) + "|"
                            + String.valueOf(TraceContext.getTicketId())
            );
            assertThat(cleanWorkerResult.get(5, TimeUnit.SECONDS))
                    .isEqualTo("null|null|null");

            // 3. 工单 B 设置新上下文，验证同一线程精准切换为工单 B，绝不残留工单 A
            TraceContext.set("trace-bbb-002", 2002L, "OPS-20261215-0002");
            Future<String> workerResultB = executor.submit(() ->
                    MDC.get(TraceContext.MDC_TRACE_ID) + "|" + MDC.get(TraceContext.MDC_TICKET_ID)
            );
            assertThat(workerResultB.get(5, TimeUnit.SECONDS))
                    .isEqualTo("trace-bbb-002|2002");
        } finally {
            executor.shutdown();
        }
    }
}
