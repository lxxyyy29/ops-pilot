package com.opspilot.common.spi;

import java.util.List;

/**
 * 通用接入适配器接口（SPI）：一种标准格式一个适配器，与被接入项目的语言无关。
 * 新增格式 = 新增一个实现并注册为 Spring Bean，不改核心证据链。
 */
public interface SignalAdapter {
    /** 适配器标识，如 otlp / jsonlog / prometheus */
    String source();

    /** 把原始载荷归一为通用信号；无法解析的行跳过，不抛异常中断整批。 */
    List<UniversalSignal> parse(String payload);
}
