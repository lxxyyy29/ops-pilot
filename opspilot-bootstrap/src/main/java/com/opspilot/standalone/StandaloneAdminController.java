package com.opspilot.standalone;

import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.model.Result;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 免 Docker 单机版专属管理接口（仅 standalone profile 生效）：
 * - GET /api/standalone/info：查看数据目录、LLM 配置状态（绝不返回 Key 明文）
 * - POST /api/standalone/import-mysql：ADMIN 可选从 MySQL 只读导入至 staging H2 并完成 12 表 + JSON 哈希核对
 */
@RestController
@RequestMapping("/api/standalone")
@Profile("standalone")
public class StandaloneAdminController {

    private final String dataDir;
    private final int serverPort;
    private final String llmApiKey;
    private final String llmBaseUrl;
    private final String llmModel;
    private final boolean patrolEnabled;

    private final StandaloneBackupService backupService;

    public StandaloneAdminController(
            @Value("${opspilot.standalone.data-dir}") String dataDir,
            @Value("${server.port:18089}") int serverPort,
            @Value("${opspilot.llm.api-key:}") String llmApiKey,
            @Value("${opspilot.llm.base-url:https://api.deepseek.com/v1}") String llmBaseUrl,
            @Value("${opspilot.llm.model:deepseek-chat}") String llmModel,
            @Value("${opspilot.patrol.enabled:true}") boolean patrolEnabled,
            StandaloneBackupService backupService) {
        this.dataDir = dataDir;
        this.serverPort = serverPort;
        this.llmApiKey = llmApiKey;
        this.llmBaseUrl = llmBaseUrl;
        this.llmModel = llmModel;
        this.patrolEnabled = patrolEnabled;
        this.backupService = backupService;
    }

    @GetMapping("/info")
    public Result<Map<String, Object>> info() {
        Path dir = Path.of(dataDir).toAbsolutePath().normalize();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("standalone", true);
        payload.put("dataDir", dir.toString());
        payload.put("port", serverPort);
        payload.put("llmConfigured", llmApiKey != null && !llmApiKey.isBlank());
        payload.put("llmBaseUrl", llmBaseUrl);
        payload.put("llmModel", llmModel);
        payload.put("stagedImportPending", Files.exists(dir.resolve(MysqlToH2Importer.STAGING_FLAG)));
        StandaloneBackupService.BackupStatus backupStatus = backupService.getBackupStatus();
        payload.put("lastBackupAt", backupStatus.lastBackupAt());
        payload.put("backupCount", backupStatus.backupCount());
        payload.put("lastBackupError", backupStatus.lastBackupError());
        payload.put("patrolEnabled", patrolEnabled);
        payload.put("patrolNotice", "桌面单机版只在软件运行期间自动巡检；需要 7×24 小时无人值守巡检请使用 Docker 服务器版。");
        return Result.ok(payload);
    }

    public record MysqlImportRequest(
            @NotBlank(message = "MySQL 地址不能为空") String host,
            @Min(1) @Max(65535) int port,
            @NotBlank(message = "数据库名不能为空") String database,
            @NotBlank(message = "用户名不能为空") String username,
            String password,
            Integer sampleSize
    ) {
    }

    @PostMapping("/import-mysql")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<MysqlToH2Importer.ImportResult> importMysql(@Valid @RequestBody MysqlImportRequest req) {
        String safeDb = req.database().trim();
        if (!safeDb.matches("[A-Za-z0-9_$-]{1,64}")) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "数据库名格式不合法");
        }
        String safeHost = req.host().trim();
        if (!safeHost.matches("[A-Za-z0-9._:\\[\\]-]{1,255}")) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "MySQL 主机地址格式不合法");
        }
        String jdbcUrl = "jdbc:mysql://" + safeHost + ":" + req.port() + "/" + safeDb
                + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true&useSSL=false&connectTimeout=5000&socketTimeout=30000";
        int sampleSize = req.sampleSize() == null ? 20 : Math.max(1, Math.min(100, req.sampleSize()));
        MysqlToH2Importer.ImportResult result = MysqlToH2Importer.importToStaging(
                jdbcUrl,
                req.username().trim(),
                req.password() == null ? "" : req.password(),
                Path.of(dataDir),
                sampleSize
        );
        return Result.ok(result);
    }
}
