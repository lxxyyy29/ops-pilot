package com.opspilot.common.mq;

/**
 * RocketMQ Topic 与 Producer/Consumer Group 统一常量
 */
public final class OpsPilotMqTopics {

    private OpsPilotMqTopics() {
    }

    public static final String ALERT_INVESTIGATE_TOPIC = "OPSPILOT_ALERT_INVESTIGATE";
    public static final String ALERT_INVESTIGATE_CONSUMER_GROUP = "OPSPILOT_ALERT_INVESTIGATE_CONSUMER";

    public static final String SOP_INGEST_TOPIC = "OPSPILOT_SOP_INGEST";
    public static final String SOP_INGEST_PRODUCER_GROUP = "OPSPILOT_SOP_INGEST_PG";

    public static final String APPROVAL_TIMEOUT_TOPIC = "OPSPILOT_APPROVAL_TIMEOUT";
    public static final String APPROVAL_TIMEOUT_CONSUMER_GROUP = "OPSPILOT_APPROVAL_TIMEOUT_CONSUMER";
}
