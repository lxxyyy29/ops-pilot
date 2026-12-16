package com.opspilot.rag.ingest;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class OpsTokenizerAndSplitterTest {

    private final OpsChineseTokenizer tokenizer = new OpsChineseTokenizer();
    private final SopMarkdownSplitter splitter = new SopMarkdownSplitter();

    @Test
    void shouldPreserveOpsDomainTermsInChineseSegmentation() {
        String segmented = tokenizer.segment("线上出现 HikariCP 连接池耗尽，伴随大Key慢查询和 FullGC 飙升");
        assertThat(segmented).contains("hikaricp");
        assertThat(segmented).contains("连接池耗尽");
        assertThat(segmented).contains("大key");
        assertThat(segmented).contains("fullgc");

        String tsQuery = tokenizer.buildSafeOrTsQuery("HikariCP 连接池耗尽怎么排查？");
        assertThat(tsQuery).contains("hikaricp").contains(" | ").contains("连接池耗尽");
    }

    @Test
    void shouldSplitMarkdownPreservingHeadingHierarchyAndOverlap() {
        String md = """
                # MySQL 排障手册
                ## 连接池耗尽
                当业务数据库连接池全部被长事务和慢 SQL 占满时，应先通过独立只读探针执行 SHOW FULL PROCESSLIST 定位慢查询。
                ## 死锁排查
                使用 SHOW ENGINE INNODB STATUS 查看最近一次死锁事务与加锁顺序。
                """;
        List<SopMarkdownSplitter.MarkdownChunk> chunks = splitter.split("MySQL-SOP", md, 200, 30);
        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).headingPath()).isEqualTo("MySQL-SOP > MySQL 排障手册 > 连接池耗尽");
        assertThat(chunks.get(1).headingPath()).isEqualTo("MySQL-SOP > MySQL 排障手册 > 死锁排查");
    }
}
