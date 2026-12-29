package com.opspilot.service;

import com.opspilot.standalone.MysqlToH2Importer;
import com.opspilot.standalone.StandaloneBackupService;
import com.opspilot.standalone.StandaloneSchemaInitializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StandaloneBackupServiceTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @TempDir
    Path tempDir;

    private JdbcTemplate openFileH2(Path dataDir, Connection[] holder) throws Exception {
        Files.createDirectories(dataDir);
        String dbFile = dataDir.resolve("opspilot").toString().replace('\\', '/');
        String url = "jdbc:h2:file:" + dbFile
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;AUTO_SERVER=FALSE;WRITE_DELAY=0";
        Connection conn = DriverManager.getConnection(url, "sa", "");
        holder[0] = conn;
        JdbcTemplate jdbc = new JdbcTemplate(new SingleConnectionDataSource(conn, true));
        StandaloneSchemaInitializer.ensureAllTables(jdbc);
        return jdbc;
    }

    @Test
    void createsReadableBackupZipAndRestoresAllTwelveTablesReadOnly() throws Exception {
        Path dataDir = tempDir.resolve("data");
        Path restoreDir = tempDir.resolve("restore");
        Connection[] holder = new Connection[1];
        try {
            JdbcTemplate jdbc = openFileH2(dataDir, holder);
            jdbc.update("""
                    INSERT INTO ops_target_project (project_key, display_name, topology_json, log_sources_json)
                    VALUES ('bk-svc', '备份实测服务', '{"nodes":[]}', '[]')
                    """);
            jdbc.update("""
                    INSERT INTO ops_ticket (ticket_no, service_name, alert_fingerprint, last_fired_at, alert_payload)
                    VALUES ('OPS-BK-001', 'bk-svc', 'fp-bk-1', CURRENT_TIMESTAMP(3), '{"msg":"test"}')
                    """);

            Clock clock = Clock.fixed(Instant.parse("2026-12-30T01:02:03Z"), SHANGHAI);
            StandaloneBackupService svc = new StandaloneBackupService(jdbc, dataDir, clock);

            assertTrue(svc.backupIfNeededToday());
            // 同日已有有效备份时跳过重复备份
            assertFalse(svc.backupIfNeededToday());

            StandaloneBackupService.BackupStatus status = svc.getBackupStatus();
            assertEquals(1, status.backupCount());
            assertNotNull(status.lastBackupAt());
            assertTrue(status.lastBackupAt().startsWith("2026-12-30T09:02:03"), status.lastBackupAt());
            assertNull(status.lastBackupError());

            Path expectedZip = dataDir.resolve("backups").resolve("opspilot-backup-20261230-090203.zip");
            assertTrue(Files.isRegularFile(expectedZip));
            assertTrue(Files.size(expectedZip) > 0);
            assertFalse(Files.exists(dataDir.resolve("backups").resolve("opspilot-backup-20261230-090203.zip.tmp")));

            // 解压并以只读方式打开 H2，核对 12 表齐全及行数一致
            Files.createDirectories(restoreDir);
            try (ZipFile zipFile = new ZipFile(expectedZip.toFile())) {
                var entries = zipFile.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (!entry.isDirectory()) {
                        Path dest = restoreDir.resolve(Path.of(entry.getName()).getFileName().toString());
                        try (InputStream in = zipFile.getInputStream(entry)) {
                            Files.copy(in, dest, StandardCopyOption.REPLACE_EXISTING);
                        }
                    }
                }
            }
            String restoreUrl = "jdbc:h2:file:" + restoreDir.resolve("opspilot").toString().replace('\\', '/')
                    + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;IFEXISTS=TRUE;ACCESS_MODE_DATA=r";
            try (Connection roConn = DriverManager.getConnection(restoreUrl, "sa", "")) {
                JdbcTemplate roJdbc = new JdbcTemplate(new SingleConnectionDataSource(roConn, true));
                for (String table : MysqlToH2Importer.ALL_TABLES) {
                    Integer cnt = roJdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
                    assertNotNull(cnt, "missing table " + table);
                }
                assertEquals(1, roJdbc.queryForObject("SELECT COUNT(*) FROM ops_target_project", Integer.class));
                assertEquals(1, roJdbc.queryForObject("SELECT COUNT(*) FROM ops_ticket", Integer.class));
            }
        } finally {
            if (holder[0] != null) {
                holder[0].close();
            }
        }
    }

    @Test
    void retainsLatestSevenOwnedBackupsAndPreservesOtherFiles() throws Exception {
        Path dataDir = tempDir.resolve("data-prune");
        Path backupsDir = dataDir.resolve("backups");
        Files.createDirectories(backupsDir);
        Connection[] holder = new Connection[1];
        try {
            JdbcTemplate jdbc = openFileH2(dataDir, holder);
            // 预置 8 份自有命名旧备份（2026-12-20 ~ 2026-12-27）
            for (int day = 20; day <= 27; day++) {
                Files.writeString(backupsDir.resolve(String.format("opspilot-backup-202612%02d-010000.zip", day)), "old-" + day);
            }
            // 命名模式外的文件与目录，必须绝不被清理
            Path customZip = backupsDir.resolve("manual-backup.zip");
            Path notes = backupsDir.resolve("notes.txt");
            Path suffixed = backupsDir.resolve("opspilot-backup-20261219-010000.zip.bak");
            Path invalidDate = backupsDir.resolve("opspilot-backup-20269999-999999.zip");
            Path matchingDir = backupsDir.resolve("opspilot-backup-20261218-010000.zip");
            Files.writeString(customZip, "keep-me");
            Files.writeString(notes, "user-note");
            Files.writeString(suffixed, "keep-bak");
            Files.writeString(invalidDate, "keep-invalid");
            Files.createDirectories(matchingDir);

            Clock clock = Clock.fixed(Instant.parse("2026-12-30T02:00:00Z"), SHANGHAI);
            StandaloneBackupService svc = new StandaloneBackupService(jdbc, dataDir, clock);

            assertTrue(svc.backupIfNeededToday());

            // 应仅剩最近 7 份（12-22..12-27 + 12-30），最旧的 12-20 与 12-21 被删除
            assertFalse(Files.exists(backupsDir.resolve("opspilot-backup-20261220-010000.zip")));
            assertFalse(Files.exists(backupsDir.resolve("opspilot-backup-20261221-010000.zip")));
            for (int day = 22; day <= 27; day++) {
                assertTrue(Files.exists(backupsDir.resolve(String.format("opspilot-backup-202612%02d-010000.zip", day))));
            }
            assertTrue(Files.exists(backupsDir.resolve("opspilot-backup-20261230-100000.zip")));

            // 命名模式外的文件与目录全部保留
            assertTrue(Files.exists(customZip));
            assertTrue(Files.exists(notes));
            assertTrue(Files.exists(suffixed));
            assertTrue(Files.exists(invalidDate));
            assertTrue(Files.isDirectory(matchingDir));
            assertEquals(7, svc.getBackupStatus().backupCount());

            // 总文件数：7 份自有 + 5 个外部项
            try (Stream<Path> all = Files.list(backupsDir)) {
                assertEquals(12L, all.count());
            }
        } finally {
            if (holder[0] != null) {
                holder[0].close();
            }
        }
    }

    @Test
    void handlesBlockedBackupsPathAndFailedBackupWithoutThrowingOrDeletingOldOnes() throws Exception {
        Path blockedDataDir = tempDir.resolve("data-blocked");
        Files.createDirectories(blockedDataDir);
        Files.writeString(blockedDataDir.resolve("backups"), "occupy-as-file");
        Connection[] holder = new Connection[1];
        try {
            JdbcTemplate jdbc = openFileH2(blockedDataDir, holder);
            Clock clock = Clock.fixed(Instant.parse("2026-12-30T03:00:00Z"), SHANGHAI);
            StandaloneBackupService svc = new StandaloneBackupService(jdbc, blockedDataDir, clock);

            assertFalse(svc.backupIfNeededToday());
            StandaloneBackupService.BackupStatus status = svc.getBackupStatus();
            assertEquals(0, status.backupCount());
            assertNull(status.lastBackupAt());
            assertNotNull(status.lastBackupError());
        } finally {
            if (holder[0] != null) {
                holder[0].close();
            }
        }

        // 验证新备份失败时绝不清理已有旧备份，并脱敏潜在凭据字段
        Path failDir = tempDir.resolve("data-fail-keep");
        Path failBackups = failDir.resolve("backups");
        Files.createDirectories(failBackups);
        for (int day = 20; day <= 27; day++) {
            Files.writeString(failBackups.resolve(String.format("opspilot-backup-202612%02d-010000.zip", day)), "old-" + day);
        }
        JdbcTemplate failingJdbc = new JdbcTemplate() {
            @Override
            public void execute(String sql) {
                throw new RuntimeException("disk error password=supersecret token=abc123");
            }
        };
        StandaloneBackupService failingSvc = new StandaloneBackupService(
                failingJdbc, failDir, Clock.fixed(Instant.parse("2026-12-30T04:00:00Z"), SHANGHAI));
        assertFalse(failingSvc.backupIfNeededToday());
        StandaloneBackupService.BackupStatus failStatus = failingSvc.getBackupStatus();
        assertEquals(8, failStatus.backupCount());
        assertNotNull(failStatus.lastBackupError());
        assertFalse(failStatus.lastBackupError().contains("supersecret"));
        assertFalse(failStatus.lastBackupError().contains("abc123"));
        assertTrue(failStatus.lastBackupError().contains("password=***"));
        assertTrue(failStatus.lastBackupError().contains("token=***"));
        try (Stream<Path> s = Files.list(failBackups)) {
            List<Path> remaining = s.toList();
            assertEquals(8, remaining.size());
        }
    }
}
