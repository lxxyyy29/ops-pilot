package com.opspilot.common.trace;

import org.springframework.core.task.TaskDecorator;

/**
 * Spring 异步线程池 MDC + TraceContext 透传装饰器：
 * 1. 提交任务瞬间在父线程捕获 TraceSnapshot
 * 2. 工作线程执行前写入 TraceContext 与 SLF4J MDC
 * 3. finally 严格恢复/清空，彻底杜绝线程池复用导致工单日志串味
 */
public class TraceTaskDecorator implements TaskDecorator {

    @Override
    public Runnable decorate(Runnable runnable) {
        TraceContext.TraceSnapshot parentSnapshot = TraceContext.capture();
        return () -> {
            TraceContext.TraceSnapshot previous = TraceContext.capture();
            try {
                TraceContext.restore(parentSnapshot);
                runnable.run();
            } finally {
                TraceContext.restore(previous);
            }
        };
    }
}
