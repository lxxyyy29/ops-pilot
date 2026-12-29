package com.opspilot.standalone;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 免 Docker 单机版 H2 数据自动备份服务（仅 standalone profile 生效）：
 * - 使用 H2 在线 BACKUP TO 输出 zip 至 data-dir/backups/opspilot-backup-yyyyMMdd-HHmmss.zip
 * - 启动就绪检查一次（当天已有有效备份则跳过），长驻运行每 6 小时复查一次
 * - 单飞互斥；先写临时文件并完整校验 zip 可读且非空，再原子改名落位
 * - 仅在新备份成功后保留最近 7 份（严格只删自有命名模式文件）
 * - 任何失败仅记 WARN 并暴露于 /api/standalone/info，绝不阻塞启动与日常使用
 */
@Service
@Profile("standalone")
public class StandaloneBackupService {

    public static final String BACKUPS_DIR_NAME = "backups";
    public static final int DEFAULT_KEEP_COUNT = 7;
    public static final long SCHEDULE_INTERVAL_MS = 6L * 60L * 60L * 1000L;

    private static final Logger log = LoggerFactory.getLogger(StandaloneBackupService.class);
    private static final DateTimeFormatter FILE_TIME_FMT =
            DateTimeFormatter.ofPattern("uuuuMMdd-HHmmss").withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter DISPLAY_TIME_FMT = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
    private static final Pattern BACKUP_FILE_PATTERN =
            Pattern.compile("^opspilot-backup-(\\d{8}-\\d{6})\\.zip$");
    private static final Pattern SECRET_KV_PATTERN =
            Pattern.compile("(?i)(password|passwd|secret|token|api[-_]?key)\\s*[:=]\\s*[^\\s;,&]+");

    private final JdbcTemplate jdbcTemplate;
    private final Path dataDir;
    private final Clock clock;
    private final int keepCount;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile String lastBackupError;

    public record BackupStatus(String lastBackupAt, int backupCount, String lastBackupError) {
    }

    private record BackupEntry(Path path, String fileName, LocalDateTime timestamp) {
    }

    @Autowired
    public StandaloneBackupService(
            @Qualifier("opspilotJdbcTemplate") JdbcTemplate jdbcTemplate,
            @Value("${opspilot.standalone.data-dir}") String dataDir) {
        this(jdbcTemplate, Path.of(dataDir), Clock.systemDefaultZone(), DEFAULT_KEEP_COUNT);
    }

    public StandaloneBackupService(JdbcTemplate jdbcTemplate, Path dataDir, Clock clock) {
        this(jdbcTemplate, dataDir, clock, DEFAULT_KEEP_COUNT);
    }

    StandaloneBackupService(JdbcTemplate jdbcTemplate, Path dataDir, Clock clock, int keepCount) {
        this.jdbcTemplate = jdbcTemplate;
        this.dataDir = dataDir.toAbsolutePath().normalize();
        this.clock = clock;
        this.keepCount = Math.max(1, keepCount);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        backupIfNeededToday();
    }

    @Scheduled(fixedDelay = SCHEDULE_INTERVAL_MS, initialDelay = SCHEDULE_INTERVAL_MS)
    public void scheduledCheck() {
        backupIfNeededToday();
    }

    /**
     * 当天已有有效备份则跳过，否则执行一次在线备份。
     *
     * @return true 表示本次实际生成了新备份；false 表示跳过或失败（失败原因已记 WARN 并写入 lastBackupError）
     */
    public boolean backupIfNeededToday() {
        return executeBackup(false);
    }

    /**
     * 强制执行一次在线备份（供测试或后续手动触发复用）。
     */
    public boolean forceBackupNow() {
        return executeBackup(true);
    }

    public BackupStatus getBackupStatus() {
        Path backupsDir = dataDir.resolve(BACKUPS_DIR_NAME);
        List<BackupEntry> entries = listOwnedBackups(backupsDir);
        String latestAt = entries.isEmpty() ? null : formatTimestamp(entries.get(0).timestamp());
        return new BackupStatus(latestAt, entries.size(), lastBackupError);
    }

    public Path getBackupsDir() {
        return dataDir.resolve(BACKUPS_DIR_NAME);
    }

    private boolean executeBackup(boolean force) {
        if (!running.compareAndSet(false, true)) {
            log.debug("Standalone H2 备份已在运行中，跳过并发触发");
            return false;
        }
        Path tmpFile = null;
        try {
            Path backupsDir = dataDir.resolve(BACKUPS_DIR_NAME);
            if (!force && hasValidBackupForToday(backupsDir)) {
                lastBackupError = null;
                log.debug("Standalone H2 当天已有有效备份，跳过重复备份");
                return false;
            }
            Files.createDirectories(backupsDir);
            LocalDateTime now = LocalDateTime.now(clock);
            String targetName = "opspilot-backup-" + now.format(FILE_TIME_FMT) + ".zip";
            Path targetFile = backupsDir.resolve(targetName);
            tmpFile = backupsDir.resolve(targetName + ".tmp");
            Files.deleteIfExists(tmpFile);

            String escapedTmp = tmpFile.toAbsolutePath().normalize().toString()
                    .replace('\\', '/')
                    .replace("'", "''");
            jdbcTemplate.execute("BACKUP TO '" + escapedTmp + "'");

            validateBackupZip(tmpFile);
            moveAtomically(tmpFile, targetFile);
            tmpFile = null;
            lastBackupError = null;

            long sizeBytes = Files.size(targetFile);
            pruneOldBackups(backupsDir, keepCount);
            log.info("Standalone H2 自动备份完成: file={}, sizeBytes={}", targetName, sizeBytes);
            return true;
        } catch (Exception ex) {
            String safeMsg = sanitizeError(ex);
            lastBackupError = safeMsg;
            log.warn("Standalone H2 自动备份失败（不阻塞启动与使用，将在下次检查自动重试）: {}", safeMsg);
            return false;
        } finally {
            if (tmpFile != null) {
                try {
                    Files.deleteIfExists(tmpFile);
                } catch (IOException ignored) {
                }
            }
            running.set(false);
        }
    }

    private boolean hasValidBackupForToday(Path backupsDir) {
        LocalDate today = LocalDate.now(clock);
        for (BackupEntry entry : listOwnedBackups(backupsDir)) {
            if (!entry.timestamp().toLocalDate().equals(today)) {
                continue;
            }
            try {
                validateBackupZip(entry.path());
                return true;
            } catch (IOException ex) {
                log.warn("检测到当天备份文件不可读，将重新备份: file={}, reason={}", entry.fileName(), sanitizeError(ex));
            }
        }
        return false;
    }

    static void validateBackupZip(Path zipPath) throws IOException {
        if (!Files.isRegularFile(zipPath, LinkOption.NOFOLLOW_LINKS) || Files.size(zipPath) <= 0L) {
            throw new IOException("备份文件不存在或为空");
        }
        int entryCount = 0;
        boolean hasMvDb = false;
        byte[] buf = new byte[8192];
        try (ZipFile zipFile = new ZipFile(zipPath.toFile())) {
            Enumeration<? extends ZipEntry> entries = zipFile.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                entryCount++;
                if (entry.getName().toLowerCase(Locale.ROOT).endsWith(".mv.db")) {
                    hasMvDb = true;
                }
                if (!entry.isDirectory()) {
                    try (InputStream in = zipFile.getInputStream(entry)) {
                        while (in.read(buf) != -1) {
                            // 读取完整流以校验 zip 条目可读与 CRC 完整
                        }
                    }
                }
            }
        }
        if (entryCount == 0 || !hasMvDb) {
            throw new IOException("备份压缩包缺少有效的 H2 数据库文件");
        }
    }

    private void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void pruneOldBackups(Path backupsDir, int maxKeep) {
        List<BackupEntry> entries = listOwnedBackups(backupsDir);
        for (int i = maxKeep; i < entries.size(); i++) {
            BackupEntry old = entries.get(i);
            try {
                Files.deleteIfExists(old.path());
                log.info("已清理超保留数量的历史备份: file={}", old.fileName());
            } catch (IOException ex) {
                log.warn("清理历史备份失败（保留不变）: file={}, reason={}", old.fileName(), sanitizeError(ex));
            }
        }
    }

    private List<BackupEntry> listOwnedBackups(Path backupsDir) {
        if (!Files.isDirectory(backupsDir, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        List<BackupEntry> entries = new ArrayList<>();
        try (Stream<Path> stream = Files.list(backupsDir)) {
            stream.forEach(path -> {
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    return;
                }
                String name = path.getFileName().toString();
                LocalDateTime parsed = parseOwnedBackupTime(name);
                if (parsed != null) {
                    entries.add(new BackupEntry(path, name, parsed));
                }
            });
        } catch (IOException ex) {
            log.warn("扫描备份目录失败: {}", sanitizeError(ex));
            return List.of();
        }
        entries.sort(Comparator.comparing(BackupEntry::timestamp).reversed()
                .thenComparing(BackupEntry::fileName, Comparator.reverseOrder()));
        return entries;
    }

    static LocalDateTime parseOwnedBackupTime(String fileName) {
        Matcher matcher = BACKUP_FILE_PATTERN.matcher(fileName);
        if (!matcher.matches()) {
            return null;
        }
        try {
            return LocalDateTime.parse(matcher.group(1), FILE_TIME_FMT);
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private String formatTimestamp(LocalDateTime time) {
        return time.atZone(clock.getZone()).format(DISPLAY_TIME_FMT);
    }

    static String sanitizeError(Throwable ex) {
        String raw = ex.getMessage();
        String combined = (raw == null || raw.isBlank())
                ? ex.getClass().getSimpleName()
                : ex.getClass().getSimpleName() + ": " + raw;
        String flattened = combined.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim();
        String redacted = SECRET_KV_PATTERN.matcher(flattened).replaceAll("$1=***");
        return redacted.length() > 240 ? redacted.substring(0, 240) + "..." : redacted;
    }
}
