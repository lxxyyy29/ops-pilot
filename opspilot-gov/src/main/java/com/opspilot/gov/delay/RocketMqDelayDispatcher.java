package com.opspilot.gov.delay;

import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * RocketMQ 5.x 通用任意延时/定时消息投递封装（位于 opspilot-gov，零业务耦合）：
 * 支持通过 syncSendDeliverTimeMills 实现精确到秒/毫秒的任意时长延时投递（如 HITL 15 分钟超时自动关单）。
 */
@Component
public class RocketMqDelayDispatcher {

    private static final Logger log = LoggerFactory.getLogger(RocketMqDelayDispatcher.class);

    private final RocketMQTemplate rocketMQTemplate;

    public RocketMqDelayDispatcher(@Autowired(required = false) RocketMQTemplate rocketMQTemplate) {
        this.rocketMQTemplate = rocketMQTemplate;
    }

    /**
     * 投递任意延时消息，返回 RocketMQ msgId（若当前环境未装配 MQ 或 broker 不可达，记录告警并返回 null，交由定时巡检兜底）
     */
    public String dispatchAfter(String topic, String bizKey, Object payload, Duration delay) {
        if (rocketMQTemplate == null) {
            log.debug("RocketMQTemplate 未装配，跳过延时消息投递: topic={}, key={}", topic, bizKey);
            return null;
        }
        long delayMs = delay != null ? Math.max(1_000L, delay.toMillis()) : 15 * 60_000L;
        long deliverTimeMs = System.currentTimeMillis() + delayMs;
        try {
            Message<Object> msg = MessageBuilder.withPayload(payload)
                    .setHeader("KEYS", bizKey)
                    .build();
            SendResult result = rocketMQTemplate.syncSendDeliverTimeMills(topic, msg, deliverTimeMs);
            String msgId = result != null ? result.getMsgId() : null;
            log.info("RocketMQ 延时消息投递成功: topic={}, key={}, delayMs={}, msgId={}",
                    topic, bizKey, delayMs, msgId);
            return msgId;
        } catch (Exception ex) {
            log.warn("RocketMQ 延时消息投递异常（不阻断主链路，交由超时巡检兜底）: topic={}, key={}, err={}",
                    topic, bizKey, ex.getMessage());
            return null;
        }
    }
}
