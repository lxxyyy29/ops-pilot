package com.opspilot.rag.ingest;

import com.huaban.analysis.jieba.JiebaSegmenter;
import com.huaban.analysis.jieba.SegToken;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 运维领域中文分词器（jieba-analysis + 运维专有词典保护）：
 * 避开 PostgreSQL 安装 C 语言中文分词插件的跨平台运维坑，在 Java 应用层生成空格分隔的
 * content_segmented 写入 PG，由生成列 to_tsvector('simple', content_segmented) 自动构建 GIN 索引。
 */
@Component
public class OpsChineseTokenizer {

    private static final Pattern VALID_TOKEN = Pattern.compile("[\\p{IsHan}a-zA-Z0-9_]+");

    /**
     * 运维专有词典（按长度降序优先保护，防止 HikariCP / 大Key / 连接池耗尽 / FullGC 等术语被切碎）
     */
    private static final List<String> OPS_DOMAIN_TERMS = List.of(
            "show full processlist",
            "rejectedexecutionexception",
            "nullpointerexception",
            "active_fingerprint",
            "opspilot-sim-slow-sql",
            "transmittablethreadlocal",
            "rocketmq积压",
            "连接池耗尽",
            "数据库连接池",
            "线程阻塞",
            "线程池拒绝",
            "缓存穿透",
            "缓存击穿",
            "缓存雪崩",
            "布隆过滤器",
            "消费积压",
            "死信队列",
            "事务消息",
            "慢查询",
            "慢sql",
            "hikaricp",
            "pgvector",
            "redisson",
            "rocketmq",
            "volatile-lru",
            "allkeys-lru",
            "last-event-id",
            "fullgc",
            "deadlock",
            "死锁",
            "大key",
            "热key",
            "oom",
            "ttft",
            "cas",
            "hitl",
            "rrf"
    ).stream().sorted(Comparator.comparingInt(String::length).reversed()).toList();

    private final JiebaSegmenter segmenter = new JiebaSegmenter();

    /**
     * 将原始文本切分为空格分隔的词元串（供写入 ops_knowledge_chunk.content_segmented）
     */
    public String segment(String text) {
        return String.join(" ", tokenize(text));
    }

    /**
     * 将查询词切分为去重词元列表（供构造 PG to_tsquery('simple', 't1 | t2')）
     */
    public List<String> tokenizeForQuery(String query) {
        Set<String> unique = new LinkedHashSet<>(tokenize(query));
        return new ArrayList<>(unique);
    }

    public List<String> tokenize(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String normalized = text.toLowerCase(Locale.ROOT);
        List<String> tokens = new ArrayList<>();

        // 1. 先提取命中的运维专有复合术语作为完整词元保留（确保精确召回）
        for (String term : OPS_DOMAIN_TERMS) {
            if (normalized.contains(term)) {
                tokens.add(term.replace(' ', '_').replace('-', '_'));
            }
        }

        // 2. 使用 Jieba SEARCH 模式切分全文（兼顾中文与英文数字）
        List<SegToken> segTokens = segmenter.process(normalized, JiebaSegmenter.SegMode.SEARCH);
        for (SegToken seg : segTokens) {
            String word = seg.word == null ? "" : seg.word.trim();
            if (word.isEmpty()) {
                continue;
            }
            if (word.length() == 1 && !Character.isIdeographic(word.charAt(0))) {
                continue;
            }
            if (VALID_TOKEN.matcher(word).matches()) {
                tokens.add(word);
            }
        }
        return tokens;
    }

    /**
     * 构造安全的 PostgreSQL simple tsquery 表达式（以 OR 连接配合 ts_rank_cd 排序，防多词严苛 AND 导致 0 召回）
     */
    public String buildSafeOrTsQuery(String query) {
        List<String> terms = tokenizeForQuery(query).stream()
                .map(t -> t.replaceAll("[^\\p{IsHan}a-zA-Z0-9_]", ""))
                .filter(t -> !t.isBlank())
                .limit(24)
                .toList();
        return String.join(" | ", terms);
    }
}
