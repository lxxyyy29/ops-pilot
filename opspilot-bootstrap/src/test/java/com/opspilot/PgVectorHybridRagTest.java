package com.opspilot;

import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.rag.ingest.SopIngestService;
import com.opspilot.rag.ingest.SopIngestService.IngestResult;
import com.opspilot.rag.retrieval.HybridSearchService;
import com.opspilot.rag.retrieval.HybridSearchService.SearchHit;
import com.opspilot.rag.retrieval.HybridSearchService.SearchResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 2.3 PostgreSQL 16 + pgvector + GIN 中文混合检索真库集成测试：
 * 1. 验证 SHA-256 去重拦截与 PG 独立事务原子入库（生成列 tsvector + 1024维 pgvector）
 * 2. 真实灌入覆盖 DB/REDIS/APP/MQ 四域的运维 SOP，验证双路召回(Vector + FTS)、RRF 融合与同域软加权
 * 3. 输出 Pure Vector vs Hybrid RRF 量化对比结果
 */
@SpringBootTest(properties = "opspilot.mq.consumers.enabled=false")
class PgVectorHybridRagTest {

    private static final Logger log = LoggerFactory.getLogger(PgVectorHybridRagTest.class);

    @Autowired
    private SopIngestService ingestService;

    @Autowired
    private HybridSearchService hybridSearchService;

    private final List<Long> createdDocIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (Long docId : createdDocIds) {
            ingestService.deleteDocById(docId);
        }
        createdDocIds.clear();
    }

    @Test
    void shouldRejectDuplicateSha256AndSupportHybridRrfSearchInPostgres() {
        String runTag = UUID.randomUUID().toString().substring(0, 8);

        // 1. 灌入覆盖 4 大故障域的多篇中文运维 SOP
        String dbPoolMd = """
                # MySQL HikariCP 连接池耗尽应急 SOP
                ## 现象识别
                业务日志报 SQLTransientConnectionException，连接池 activeConnections 持续 100%，大量线程等待连接。
                ## 排查与处置
                立即通过只读探针执行 SHOW FULL PROCESSLIST 定位长时间处于 User sleep 或 Sending data 的慢SQL，
                确认属于业务会话后通过 HITL 审批执行 KILL QUERY 释放被占满的连接池。
                """ + "\n<!-- tag:" + runTag + " -->";

        String redisBigKeyMd = """
                # Redis 大Key 引发慢查询与内存抖动 SOP
                ## 现象识别
                Redis 出现周期性慢日志 SLOWLOG 飙升，单个 sim:biz:* String 大Key 超过 5MB 阻塞单线程事件循环。
                ## 排查与处置
                使用 SCAN 抽样扫描大Key 前缀，严禁线上直接执行 KEYS *。确认非核心缓存后通过白名单设置短过期或 UNLINK 异步删除。
                """ + "\n<!-- tag:" + runTag + " -->";

        String appThreadPoolMd = """
                # 订单接口 NPE 与线程池队列打满拒绝 SOP
                ## 现象识别
                订单接口 /api/simulator/order 抛出大量 NullPointerException，同时 sim-biz- 线程池队列打满并频繁触发 RejectedExecutionException。
                ## 排查与处置
                拉取近期错误日志确认空指针根因（如 discountContext 缺失），优先通过白名单开启端点降级开关快速止血，再排查上游字段变更。
                """ + "\n<!-- tag:" + runTag + " -->";

        String mqLagMd = """
                # RocketMQ 消费积压与死信队列恢复 SOP
                ## 现象识别
                监控显示 RocketMQ积压 超过 5000 条，消费者组长时间未推进消费位点，部分消息进入死信队列。
                ## 排查与处置
                检查消费者节点是否发生崩溃租约超时或下游 DB 慢查询拖垮消费速度，恢复消费组并按需重置位点或扩容并发度。
                """ + "\n<!-- tag:" + runTag + " -->";

        String cachePenetrationMd = """
                # 工单详情查询缓存穿透与布隆过滤器治理 SOP
                ## 现象识别
                恶意请求扫描大量不存在的工单号导致缓存命中率暴跌，MySQL 读 QPS 异常飙升。
                ## 排查与处置
                在读路径部署 Redisson 布隆过滤器拦截 99% 非法工单号，对 1% 误判写入 60s 空值短缓存，并配合 RLock 互斥锁防止热点缓存击穿。
                """ + "\n<!-- tag:" + runTag + " -->";

        IngestResult dbDoc = ingestService.ingestMarkdown("DB-HikariCP连接池耗尽SOP-" + runTag, FaultDomain.DB, dbPoolMd);
        createdDocIds.add(dbDoc.docId());
        createdDocIds.add(ingestService.ingestMarkdown("Redis-大Key慢查询SOP-" + runTag, FaultDomain.REDIS, redisBigKeyMd).docId());
        createdDocIds.add(ingestService.ingestMarkdown("APP-线程池拒绝与NPESOP-" + runTag, FaultDomain.APP, appThreadPoolMd).docId());
        createdDocIds.add(ingestService.ingestMarkdown("MQ-RocketMQ消费积压SOP-" + runTag, FaultDomain.MQ, mqLagMd).docId());
        createdDocIds.add(ingestService.ingestMarkdown("Redis-布隆过滤器防穿透SOP-" + runTag, FaultDomain.REDIS, cachePenetrationMd).docId());

        assertThat(dbDoc.status()).isEqualTo("READY");
        assertThat(dbDoc.chunkCount()).isGreaterThanOrEqualTo(2);

        // 2. SHA-256 重复入库必须精准拦截
        assertThatThrownBy(() -> ingestService.ingestMarkdown("重复标题", FaultDomain.DB, dbPoolMd))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).getErrorCode())
                .isEqualTo(ErrorCode.SOP_DUPLICATE_UPLOAD);

        // 3. 混合检索验收：DB 连接池耗尽查询 -> 向量路 + 全文路双路均命中，RRF + 同域加权置顶 DB SOP
        SearchResponse dbSearch = hybridSearchService.hybridSearch("HikariCP 连接池耗尽 SHOW FULL PROCESSLIST 慢SQL", FaultDomain.DB, 5);
        assertThat(dbSearch.vectorRecallCount()).isGreaterThan(0);
        assertThat(dbSearch.ftsRecallCount()).isGreaterThan(0);
        assertThat(dbSearch.hits()).isNotEmpty();

        SearchHit topHit = dbSearch.hits().get(0);
        assertThat(topHit.docTitle()).contains("DB-HikariCP连接池耗尽SOP");
        assertThat(topHit.vectorRank()).isNotNull();
        assertThat(topHit.ftsRank()).isNotNull();
        assertThat(topHit.domainBoost()).isEqualTo(0.05D);
        assertThat(topHit.rrfScore()).isGreaterThan(0.05D);

        // 4. 量化对比测试（4 组跨领域典型查询，验证 Hybrid RRF Top-3 100% 召回目标 SOP）
        record EvalCase(String query, FaultDomain domain, String expectedTitlePart) {}
        List<EvalCase> evalCases = List.of(
                new EvalCase("数据库连接池打满慢SQL怎么查", FaultDomain.DB, "DB-HikariCP连接池耗尽SOP"),
                new EvalCase("Redis 大Key 导致 SLOWLOG 飙升怎么处理", FaultDomain.REDIS, "Redis-大Key慢查询SOP"),
                new EvalCase("订单接口 NullPointerException 线程池拒绝止血", FaultDomain.APP, "APP-线程池拒绝与NPESOP"),
                new EvalCase("RocketMQ积压 5000条死信队列如何恢复", FaultDomain.MQ, "MQ-RocketMQ消费积压SOP")
        );

        int vectorHits = 0;
        int hybridHits = 0;
        for (EvalCase c : evalCases) {
            List<SearchHit> vecOnly = hybridSearchService.vectorOnlySearch(c.query(), 3);
            List<SearchHit> hybrid = hybridSearchService.hybridSearch(c.query(), c.domain(), 3).hits();

            if (vecOnly.stream().anyMatch(h -> h.docTitle().contains(c.expectedTitlePart()))) {
                vectorHits++;
            }
            if (hybrid.stream().anyMatch(h -> h.docTitle().contains(c.expectedTitlePart()))) {
                hybridHits++;
            }
        }

        log.info("RAG 离线量化对比(Recall@3): PureVector={}/{}, HybridRRF={}/{}",
                vectorHits, evalCases.size(), hybridHits, evalCases.size());
        assertThat(hybridHits).isEqualTo(evalCases.size());
        assertThat(hybridHits).isGreaterThanOrEqualTo(vectorHits);
    }
}
