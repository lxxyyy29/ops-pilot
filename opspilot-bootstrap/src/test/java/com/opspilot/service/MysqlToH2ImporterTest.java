package com.opspilot.service;

import com.opspilot.standalone.MysqlToH2Importer;
import com.opspilot.standalone.StandaloneSchemaInitializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MysqlToH2ImporterTest {

    @TempDir
    Path tempDir;

    @Test
    void importMapsColumnsByNameAndPreservesChineseJsonAndSequence() throws Exception {
        String srcUrl = "jdbc:h2:mem:src_reorder_" + System.nanoTime()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1";
        String dstUrl = "jdbc:h2:mem:dst_reorder_" + System.nanoTime()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1";

        try (Connection src = DriverManager.getConnection(srcUrl, "sa", "");
             Connection dst = DriverManager.getConnection(dstUrl, "sa", "")) {
            StandaloneSchemaInitializer.ensureAllTables(new JdbcTemplate(new SingleConnectionDataSource(src, true)));
            // 模拟存量 MySQL ALTER 尾插列顺序不一致，以及多出源库旧列
            try (Statement st = src.createStatement()) {
                st.execute("DROP TABLE ops_target_project");
                st.execute("""
                        CREATE TABLE ops_target_project (
                          id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                          display_name VARCHAR(128) NOT NULL,
                          project_key VARCHAR(64) NOT NULL,
                          project_type VARCHAR(32) NOT NULL DEFAULT 'GENERIC',
                          source_mode VARCHAR(16) NOT NULL DEFAULT 'NONE',
                          topology_json LONGTEXT NOT NULL,
                          log_sources_json LONGTEXT NOT NULL,
                          patrol_enabled TINYINT(1) NOT NULL DEFAULT 0,
                          patrol_interval_sec INT NOT NULL DEFAULT 60,
                          enabled TINYINT(1) NOT NULL DEFAULT 1,
                          create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                          update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                          signal_config_json LONGTEXT NULL,
                          legacy_unused_col VARCHAR(32) NULL
                        )
                        """);
                st.execute("""
                        INSERT INTO ops_target_project
                        (id, display_name, project_key, project_type, source_mode, topology_json, log_sources_json, patrol_enabled, patrol_interval_sec, enabled, signal_config_json, legacy_unused_col)
                        VALUES (15, '中文商城', 'shop-cn', 'JAVA', 'NONE', '{"nodes":[{"id":"n1","name":"订单服务"}]}', '[]', 0, 60, 1, '{"mode":"PULL"}', 'ignored')
                        """);
                st.execute("""
                        INSERT INTO ops_ticket
                        (id, ticket_no, service_name, alert_fingerprint, fault_domain, severity, status, diagnosis_mode, alert_count, last_fired_at, alert_payload, target_project_id, rca_summary)
                        VALUES (94, 'OPS-TEST-94', 'shop-cn', 'fp-94', 'APP', 'P0', 'RESOLVED', 'AI', 2, CURRENT_TIMESTAMP(3), '{"msg":"数据库连接池耗尽"}', 15, '定位到 HikariPool 耗尽')
                        """);
            }

            List<MysqlToH2Importer.TableReport> reports = new ArrayList<>();
            MysqlToH2Importer.ImportResult res = MysqlToH2Importer.importBetweenConnections(src, dst, tempDir, 20, reports);

            assertTrue(res.ok(), res.message());
            assertEquals(12, reports.size());
            assertTrue(reports.stream().allMatch(MysqlToH2Importer.TableReport::matched));
            assertEquals(2L, res.totalSourceRows());
            assertEquals(2L, res.totalTargetRows());

            JdbcTemplate dstJdbc = new JdbcTemplate(new SingleConnectionDataSource(dst, true));
            assertEquals("中文商城", dstJdbc.queryForObject("SELECT display_name FROM ops_target_project WHERE id = 15", String.class));
            assertEquals("{\"mode\":\"PULL\"}", dstJdbc.queryForObject("SELECT signal_config_json FROM ops_target_project WHERE id = 15", String.class));
            assertEquals("{\"msg\":\"数据库连接池耗尽\"}", dstJdbc.queryForObject("SELECT alert_payload FROM ops_ticket WHERE id = 94", String.class));

            // 验证 AUTO_INCREMENT 已推进到 MAX(id)+1 之上
            dstJdbc.update("INSERT INTO ops_target_project (project_key, display_name, topology_json, log_sources_json) VALUES ('new-p', '新项目', '{}', '[]')");
            Long newId = dstJdbc.queryForObject("SELECT id FROM ops_target_project WHERE project_key = 'new-p'", Long.class);
            assertNotNull(newId);
            assertTrue(newId > 15L);
        }
    }

    @Test
    void stagingSwapBacksUpPreviousDbAndDeletesFlag() throws Exception {
        Path existing = tempDir.resolve("opspilot.mv.db");
        Path staged = tempDir.resolve(MysqlToH2Importer.STAGING_PREFIX + ".mv.db");
        Path flag = tempDir.resolve(MysqlToH2Importer.STAGING_FLAG);
        Files.writeString(existing, "old-db");
        Files.writeString(staged, "new-db");
        Files.writeString(flag, "ready");

        Path backup = MysqlToH2Importer.applyStagedIfPresent(tempDir);
        assertNotNull(backup);
        assertTrue(Files.exists(backup));
        assertEquals("old-db", Files.readString(backup));
        assertEquals("new-db", Files.readString(existing));
        assertFalse(Files.exists(staged));
        assertFalse(Files.exists(flag));

        assertNull(MysqlToH2Importer.applyStagedIfPresent(tempDir));
    }

    @Test
    void deleteStagingFilesCleansUpOnRollback() throws Exception {
        Files.writeString(tempDir.resolve(MysqlToH2Importer.STAGING_PREFIX + ".mv.db"), "tmp");
        Files.writeString(tempDir.resolve(MysqlToH2Importer.STAGING_PREFIX + ".trace.db"), "trace");
        Files.writeString(tempDir.resolve(MysqlToH2Importer.STAGING_FLAG), "ready");

        MysqlToH2Importer.deleteStagingFiles(tempDir);
        assertFalse(Files.exists(tempDir.resolve(MysqlToH2Importer.STAGING_PREFIX + ".mv.db")));
        assertFalse(Files.exists(tempDir.resolve(MysqlToH2Importer.STAGING_PREFIX + ".trace.db")));
        assertFalse(Files.exists(tempDir.resolve(MysqlToH2Importer.STAGING_FLAG)));
    }
}
