package com.opspilot.standalone;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * MySQL -> H2 显式列名只读数据迁移器：
 * - 源库强制 setReadOnly(true)，绝不修改源库
 * - 按 ResultSetMetaData 列名与目标表列集合求交集，规避 ALTER TABLE 尾插导致的列顺序差异
 * - 全 12 表行数精确核对 + 抽样 JSON/长文本列 SHA-256 哈希核对；任一不一致立即删 staging 文件回滚
 */
public final class MysqlToH2Importer {

    public static final List<String> ALL_TABLES = List.of(
            "ops_target_project",
            "ops_ticket",
            "ops_ticket_action",
            "ops_ticket_event",
            "ops_audit_log",
            "ops_mq_idempotent",
            "ops_signal",
            "ops_api_key",
            "ops_api_audit",
            "ops_notify_channel",
            "ops_notify_delivery",
            "ops_action_item"
    );

    private static final Map<String, List<String>> JSON_SAMPLE_COLS = Map.of(
            "ops_target_project", List.of("topology_json", "log_sources_json", "probe_config_json", "remediation_webhooks_json", "signal_config_json"),
            "ops_ticket", List.of("alert_payload", "rca_verdict_json", "evidence_snapshot"),
            "ops_ticket_action", List.of("tool_params_json"),
            "ops_ticket_event", List.of("payload_json"),
            "ops_audit_log", List.of("detail_json"),
            "ops_signal", List.of("attributes_json")
    );

    private static final Set<String> AUTO_INCREMENT_TABLES = Set.of(
            "ops_target_project", "ops_ticket", "ops_ticket_event", "ops_audit_log",
            "ops_mq_idempotent", "ops_signal", "ops_api_key", "ops_api_audit",
            "ops_notify_channel", "ops_notify_delivery", "ops_action_item"
    );

    public static final String STAGING_PREFIX = "opspilot-import-ready";
    public static final String STAGING_FLAG = "opspilot-import-ready.flag";

    private MysqlToH2Importer() {
    }

    public record TableReport(
            String tableName,
            long sourceRows,
            long targetRows,
            int mappedColumns,
            int sampledJsonCells,
            String sourceSampleHash,
            String targetSampleHash,
            boolean matched
    ) {
    }

    public record ImportResult(
            boolean ok,
            boolean rolledBack,
            boolean stagedForRestart,
            String targetDbDir,
            long totalSourceRows,
            long totalTargetRows,
            String message,
            List<TableReport> tables
    ) {
    }

    public static ImportResult importToStaging(
            String mysqlJdbcUrl, String mysqlUser, String mysqlPassword, Path targetDataDir, int sampleSize) {
        Path dir = targetDataDir.toAbsolutePath().normalize();
        List<TableReport> reports = new ArrayList<>();
        try {
            Files.createDirectories(dir);
            deleteStagingFiles(dir);
        } catch (IOException ex) {
            return new ImportResult(false, true, false, dir.toString(), 0, 0,
                    "无法准备临时导入目录: " + ex.getMessage(), List.of());
        }

        String stagingUrl = buildH2FileUrl(dir.resolve(STAGING_PREFIX));
        int safeSample = Math.max(1, Math.min(200, sampleSize));

        try (Connection srcConn = DriverManager.getConnection(mysqlJdbcUrl, mysqlUser, mysqlPassword)) {
            srcConn.setReadOnly(true);
            srcConn.setAutoCommit(false);

            try (Connection dstConn = DriverManager.getConnection(stagingUrl, "sa", "")) {
                ImportResult result = importBetweenConnections(srcConn, dstConn, dir, safeSample, reports);
                if (!result.ok()) {
                    try {
                        dstConn.close();
                    } catch (SQLException ignored) {
                    }
                    deleteStagingFiles(dir);
                    return new ImportResult(false, true, false, dir.toString(),
                            result.totalSourceRows(), result.totalTargetRows(),
                            result.message(), result.tables());
                }
            }
            Files.writeString(dir.resolve(STAGING_FLAG), LocalDateTime.now().toString(), StandardCharsets.UTF_8);
            long totalSrc = reports.stream().mapToLong(TableReport::sourceRows).sum();
            long totalDst = reports.stream().mapToLong(TableReport::targetRows).sum();
            return new ImportResult(true, false, true, dir.toString(), totalSrc, totalDst,
                    "12 表行数与抽样 JSON 哈希全部核对通过（源库只读未改）；重启后自动生效并备份原数据。", reports);
        } catch (Exception ex) {
            deleteStagingFiles(dir);
            long totalSrc = reports.stream().mapToLong(TableReport::sourceRows).sum();
            long totalDst = reports.stream().mapToLong(TableReport::targetRows).sum();
            return new ImportResult(false, true, false, dir.toString(), totalSrc, totalDst,
                    "导入失败并已自动删除临时 H2 文件（原数据未受影响）: " + ex.getMessage(), reports);
        }
    }

    public static ImportResult importBetweenConnections(
            Connection srcConn, Connection dstConn, Path targetDir, int sampleSize, List<TableReport> outReports)
            throws SQLException {
        JdbcTemplate dstJdbc = new JdbcTemplate(new SingleConnectionDataSource(dstConn, true));
        StandaloneSchemaInitializer.ensureAllTables(dstJdbc);

        dstConn.setAutoCommit(false);
        try (Statement st = dstConn.createStatement()) {
            st.execute("SET REFERENTIAL_INTEGRITY FALSE");
        }

        boolean allMatched = true;
        List<String> mismatchMsgs = new ArrayList<>();
        long totalSrc = 0;
        long totalDst = 0;

        for (String table : ALL_TABLES) {
            TableReport report = copyAndVerifyTable(srcConn, dstConn, table, sampleSize);
            outReports.add(report);
            totalSrc += report.sourceRows();
            totalDst += report.targetRows();
            if (!report.matched()) {
                allMatched = false;
                mismatchMsgs.add(table + "(src=" + report.sourceRows() + ",dst=" + report.targetRows() + ")");
            }
        }

        try (Statement st = dstConn.createStatement()) {
            st.execute("SET REFERENTIAL_INTEGRITY TRUE");
        }
        dstConn.commit();

        String msg = allMatched
                ? "12 表行数与抽样 JSON 哈希全部核对通过"
                : "核对未通过: " + String.join(", ", mismatchMsgs);
        return new ImportResult(allMatched, !allMatched, false,
                targetDir == null ? "" : targetDir.toString(), totalSrc, totalDst, msg, outReports);
    }

    private static TableReport copyAndVerifyTable(Connection srcConn, Connection dstConn, String table, int sampleSize)
            throws SQLException {
        Set<String> targetCols = readTableColumns(dstConn, table);
        long srcCount = countRows(srcConn, table);
        List<String> mappedCols = new ArrayList<>();
        long copied = 0;

        try (Statement srcStmt = srcConn.createStatement()) {
            srcStmt.setFetchSize(200);
            try (ResultSet rs = srcStmt.executeQuery("SELECT * FROM " + table)) {
                ResultSetMetaData meta = rs.getMetaData();
                List<Integer> srcIndexes = new ArrayList<>();
                for (int i = 1; i <= meta.getColumnCount(); i++) {
                    String colName = meta.getColumnLabel(i).toLowerCase(Locale.ROOT);
                    if (targetCols.contains(colName)) {
                        mappedCols.add(colName);
                        srcIndexes.add(i);
                    }
                }
                if (mappedCols.isEmpty()) {
                    throw new SQLException("表 " + table + " 无匹配列名");
                }
                String colsSql = String.join(", ", mappedCols);
                String qs = String.join(", ", java.util.Collections.nCopies(mappedCols.size(), "?"));
                String insertSql = "INSERT INTO " + table + " (" + colsSql + ") VALUES (" + qs + ")";
                try (PreparedStatement ps = dstConn.prepareStatement(insertSql)) {
                    while (rs.next()) {
                        for (int idx = 0; idx < srcIndexes.size(); idx++) {
                            ps.setObject(idx + 1, rs.getObject(srcIndexes.get(idx)));
                        }
                        ps.addBatch();
                        copied++;
                        if (copied % 200 == 0) {
                            ps.executeBatch();
                        }
                    }
                    ps.executeBatch();
                }
            }
        }

        if (AUTO_INCREMENT_TABLES.contains(table) && mappedCols.contains("id")) {
            resetAutoIncrement(dstConn, table);
        }
        long dstCount = countRows(dstConn, table);
        List<String> jsonCols = JSON_SAMPLE_COLS.getOrDefault(table, List.of()).stream()
                .filter(mappedCols::contains).toList();
        SampleHash srcHash = computeSampleHash(srcConn, table, jsonCols, sampleSize, mappedCols.contains("id"));
        SampleHash dstHash = computeSampleHash(dstConn, table, jsonCols, sampleSize, mappedCols.contains("id"));
        boolean matched = (srcCount == dstCount) && srcHash.hash().equals(dstHash.hash());
        return new TableReport(table, srcCount, dstCount, mappedCols.size(),
                srcHash.cells(), srcHash.hash(), dstHash.hash(), matched);
    }

    private record SampleHash(int cells, String hash) {
    }

    private static SampleHash computeSampleHash(
            Connection conn, String table, List<String> jsonCols, int sampleSize, boolean hasId) throws SQLException {
        if (jsonCols.isEmpty()) {
            return new SampleHash(0, "N/A");
        }
        String selectCols = hasId ? ("id, " + String.join(", ", jsonCols)) : String.join(", ", jsonCols);
        String orderBy = hasId ? " ORDER BY id ASC" : "";
        String sql = "SELECT " + selectCols + " FROM " + table + orderBy + " LIMIT " + sampleSize;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            int cells = 0;
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    if (hasId) {
                        md.update(String.valueOf(rs.getObject(1)).getBytes(StandardCharsets.UTF_8));
                        md.update((byte) '|');
                    }
                    int start = hasId ? 2 : 1;
                    for (int i = 0; i < jsonCols.size(); i++) {
                        String raw = normalizeSampleValue(rs.getString(start + i));
                        md.update(jsonCols.get(i).getBytes(StandardCharsets.UTF_8));
                        md.update((byte) '=');
                        md.update(raw.getBytes(StandardCharsets.UTF_8));
                        md.update((byte) '\n');
                        cells++;
                    }
                }
            }
            return new SampleHash(cells, HexFormat.of().formatHex(md.digest()));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("缺少 SHA-256 算法", ex);
        }
    }

    private static String normalizeSampleValue(String raw) {
        if (raw == null) {
            return "<NULL>";
        }
        // 去除无语义空白差异，保留 JSON 与中文实际内容
        return raw.trim();
    }

    private static void resetAutoIncrement(Connection dstConn, String table) throws SQLException {
        long maxId = 0;
        try (Statement st = dstConn.createStatement(); ResultSet rs = st.executeQuery("SELECT COALESCE(MAX(id), 0) FROM " + table)) {
            if (rs.next()) {
                maxId = rs.getLong(1);
            }
        }
        if (maxId > 0) {
            try (Statement st = dstConn.createStatement()) {
                st.execute("ALTER TABLE " + table + " ALTER COLUMN id RESTART WITH " + (maxId + 1));
            }
        }
    }

    private static Set<String> readTableColumns(Connection conn, String table) throws SQLException {
        Set<String> cols = new HashSet<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM " + table + " WHERE 1=0")) {
            ResultSetMetaData meta = rs.getMetaData();
            for (int i = 1; i <= meta.getColumnCount(); i++) {
                cols.add(meta.getColumnLabel(i).toLowerCase(Locale.ROOT));
            }
        }
        return cols;
    }

    private static long countRows(Connection conn, String table) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    /**
     * 在打开主 H2 文件前检查 staging 标记，若存在则备份旧库并原子切换。
     */
    public static Path applyStagedIfPresent(Path dataDir) throws IOException {
        Path dir = dataDir.toAbsolutePath().normalize();
        Path flag = dir.resolve(STAGING_FLAG);
        Path stagedMv = dir.resolve(STAGING_PREFIX + ".mv.db");
        if (!Files.exists(flag) || !Files.exists(stagedMv)) {
            return null;
        }
        Path targetMv = dir.resolve("opspilot.mv.db");
        Path backupPath = null;
        if (Files.exists(targetMv)) {
            Path backups = dir.resolve("backups");
            Files.createDirectories(backups);
            String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
            backupPath = backups.resolve("opspilot-pre-import-" + stamp + ".mv.db");
            Files.move(targetMv, backupPath, StandardCopyOption.REPLACE_EXISTING);
        }
        Files.move(stagedMv, targetMv, StandardCopyOption.REPLACE_EXISTING);
        Files.deleteIfExists(dir.resolve(STAGING_PREFIX + ".trace.db"));
        Files.deleteIfExists(flag);
        return backupPath;
    }

    public static void deleteStagingFiles(Path dataDir) {
        try {
            Files.deleteIfExists(dataDir.resolve(STAGING_PREFIX + ".mv.db"));
            Files.deleteIfExists(dataDir.resolve(STAGING_PREFIX + ".trace.db"));
            Files.deleteIfExists(dataDir.resolve(STAGING_FLAG));
        } catch (IOException ignored) {
        }
    }

    private static String buildH2FileUrl(Path prefix) {
        return "jdbc:h2:file:" + prefix.toAbsolutePath().normalize().toString().replace('\\', '/')
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;AUTO_SERVER=FALSE;WRITE_DELAY=0";
    }
}
