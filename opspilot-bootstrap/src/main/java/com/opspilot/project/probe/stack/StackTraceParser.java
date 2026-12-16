package com.opspilot.project.probe.stack;

import com.opspilot.common.spi.ProjectProbePort.RootExceptionEvidence;

import java.util.List;

/**
 * 多语言异常堆栈提取 SPI：
 * 负责将日志文本按完整异常块聚合、过滤构建/框架噪音，提取最底层根异常与业务源码 文件:行号。
 */
public interface StackTraceParser {

    String language();

    /**
     * 判断日志内容是否命中本语言堆栈特征
     */
    boolean supports(String content);

    /**
     * 提取按最新优先排序的结构化根异常块
     */
    List<RootExceptionEvidence> extract(
            String content,
            String sourceName,
            String sourceType,
            String basePackage,
            int maxBlocks
    );
}
