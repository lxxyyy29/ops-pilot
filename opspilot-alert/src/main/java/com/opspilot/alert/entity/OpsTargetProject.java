package com.opspilot.alert.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 通用接入项目档案实体（对应 MySQL ops_target_project）
 */
@Data
@TableName("ops_target_project")
public class OpsTargetProject {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String projectKey;

    private String displayName;

    private String projectType;

    /**
     * 源码模式：NONE / LOCAL_PATH / REMOTE_GIT
     */
    private String sourceMode;

    private String repoRoot;

    private String gitRepoUrl;

    private String gitBranch;

    private String basePackage;

    /**
     * 服务拓扑与依赖边 JSON（List<TopologyNode>）
     */
    private String topologyJson;

    /**
     * 多源日志配置 JSON（LOCAL_FILE / DOCKER_CONTAINER / REMOTE_HTTP_TAIL）
     */
    private String logSourcesJson;

    /**
     * 可选标准运行态指标探针配置 JSON（Actuator / Prometheus）
     */
    private String probeConfigJson;

    private Boolean patrolEnabled;

    private Integer patrolIntervalSec;

    /**
     * 远端预登记白名单自愈 Webhook 配置 JSON
     */
    private String remediationWebhooksJson;

    /**
     * 私有仓库只读令牌密文（AES-256-GCM，v1: 前缀；永不回显、永不进日志/证据链）
     */
    private String gitTokenCipher;

    /**
     * 服务器信号配置 JSON（SignalConfig：health/logs/metrics 地址与采集方式）
     */
    private String signalConfigJson;

    private Boolean enabled;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
