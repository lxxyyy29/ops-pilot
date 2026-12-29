package com.opspilot.standalone;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * 离线 CLI 迁移入口（密码仅经环境变量 OPSPILOT_IMPORT_MYSQL_PASSWORD 读取，严禁放命令行参数或日志）。
 * 示例：
 *   java -cp opspilot-standalone.jar -Dloader.main=com.opspilot.standalone.MysqlToH2ImporterCli \
 *     org.springframework.boot.loader.launch.PropertiesLauncher \
 *     --mysql-url=jdbc:mysql://127.0.0.1:13306/opspilot --mysql-user=root --h2-dir=C:\path\data --swap
 */
public final class MysqlToH2ImporterCli {

    private MysqlToH2ImporterCli() {
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> opts = parseArgs(args);
        String mysqlUrl = opts.get("mysql-url");
        String mysqlUser = opts.getOrDefault("mysql-user", "root");
        String h2Dir = opts.get("h2-dir");
        boolean swap = opts.containsKey("swap");
        int sampleSize = Integer.parseInt(opts.getOrDefault("sample-size", "20"));
        String mysqlPassword = System.getenv("OPSPILOT_IMPORT_MYSQL_PASSWORD");

        if (mysqlUrl == null || mysqlUrl.isBlank() || h2Dir == null || h2Dir.isBlank()) {
            System.err.println("用法：--mysql-url=jdbc:mysql://... --mysql-user=root --h2-dir=<目录> [--sample-size=20] [--swap]");
            System.exit(2);
        }
        if (mysqlPassword == null) {
            mysqlPassword = "";
        }

        MysqlToH2Importer.ImportResult result = MysqlToH2Importer.importToStaging(
                mysqlUrl, mysqlUser, mysqlPassword, Path.of(h2Dir), sampleSize);
        if (result.ok() && swap) {
            Path backup = MysqlToH2Importer.applyStagedIfPresent(Path.of(h2Dir));
            if (backup != null) {
                System.err.println("已备份旧 H2 数据至: " + backup);
            }
        }
        System.out.println(new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(result));
        if (!result.ok()) {
            System.exit(1);
        }
    }

    private static Map<String, String> parseArgs(String[] args) {
        Map<String, String> map = new HashMap<>();
        for (String arg : args) {
            if (!arg.startsWith("--")) {
                continue;
            }
            int eq = arg.indexOf('=');
            if (eq > 2) {
                map.put(arg.substring(2, eq), arg.substring(eq + 1));
            } else {
                map.put(arg.substring(2), "true");
            }
        }
        return map;
    }
}
