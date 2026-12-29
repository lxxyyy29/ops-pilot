package com.opspilot.standalone;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.ibatis.mapping.DatabaseIdProvider;
import org.apache.ibatis.mapping.VendorDatabaseIdProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * 免 Docker 单机版数据源配置（仅 standalone profile 生效）：
 * - 控制面主库：嵌入式 H2 文件库（MODE=MySQL，数据落本机应用数据目录）
 * - 靶场 / 探针 / RAG 向量库：轻量 H2 内存占位库，避免启动时连接 MySQL / PostgreSQL
 */
@Configuration
@Profile("standalone")
public class StandaloneDataSourceConfig {

    @Bean(name = "opspilotDataSource")
    @Primary
    public HikariDataSource opspilotDataSource(
            @Value("${opspilot.standalone.data-dir}") String dataDir) throws IOException {
        Path dir = Path.of(dataDir).toAbsolutePath().normalize();
        Files.createDirectories(dir);
        MysqlToH2Importer.applyStagedIfPresent(dir);
        String dbFile = dir.resolve("opspilot").toString().replace('\\', '/');
        HikariConfig cfg = new HikariConfig();
        cfg.setPoolName("opspilot-standalone-h2-pool");
        cfg.setDriverClassName("org.h2.Driver");
        cfg.setJdbcUrl("jdbc:h2:file:" + dbFile
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;AUTO_SERVER=FALSE;WRITE_DELAY=0");
        cfg.setUsername("sa");
        cfg.setPassword("");
        cfg.setMaximumPoolSize(5);
        cfg.setMinimumIdle(1);
        cfg.setConnectionTimeout(5000);
        return new HikariDataSource(cfg);
    }

    @Bean(name = "opspilotJdbcTemplate")
    @Primary
    public JdbcTemplate opspilotJdbcTemplate(@Qualifier("opspilotDataSource") DataSource ds) {
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        // 必须在 TargetProjectService 等 Bean 构造之前建表，避免其用 MySQL JSON 类型建出 H2 双引号转义列
        StandaloneSchemaInitializer.ensureAllTables(jdbc);
        return jdbc;
    }

    @Bean(name = "opspilotTransactionManager")
    @Primary
    public PlatformTransactionManager opspilotTransactionManager(@Qualifier("opspilotDataSource") DataSource ds) {
        return new DataSourceTransactionManager(ds);
    }

    @Bean(name = "simulatorTargetDataSource")
    public HikariDataSource simulatorTargetDataSource() {
        return memoryStubPool("opspilot-sim-stub-pool", "opspilot_sim_stub", 2, false);
    }

    @Bean(name = "simulatorJdbcTemplate")
    public JdbcTemplate simulatorJdbcTemplate(@Qualifier("simulatorTargetDataSource") DataSource ds) {
        return new JdbcTemplate(ds);
    }

    @Bean(name = "probeDataSource")
    public HikariDataSource probeDataSource() {
        return memoryStubPool("opspilot-probe-stub-pool", "opspilot_sim_stub", 1, true);
    }

    @Bean(name = "probeJdbcTemplate")
    public JdbcTemplate probeJdbcTemplate(@Qualifier("probeDataSource") DataSource ds) {
        return new JdbcTemplate(ds);
    }

    @Bean(name = "pgRagDataSource")
    public HikariDataSource pgRagDataSource() {
        return memoryStubPool("opspilot-rag-stub-pool", "opspilot_rag_stub", 1, false);
    }

    @Bean(name = "pgRagJdbcTemplate")
    public JdbcTemplate pgRagJdbcTemplate(@Qualifier("pgRagDataSource") DataSource ds) {
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS ops_knowledge_doc (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    doc_title VARCHAR(255), fault_domain VARCHAR(32),
                    source_hash VARCHAR(128), status VARCHAR(32),
                    chunk_count INT DEFAULT 0, create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
        return jdbc;
    }

    @Bean(name = "pgRagTransactionManager")
    public PlatformTransactionManager pgRagTransactionManager(@Qualifier("pgRagDataSource") DataSource ds) {
        return new DataSourceTransactionManager(ds);
    }

    @Bean
    public DatabaseIdProvider databaseIdProvider() {
        VendorDatabaseIdProvider provider = new VendorDatabaseIdProvider();
        Properties props = new Properties();
        props.setProperty("MySQL", "mysql");
        props.setProperty("H2", "h2");
        provider.setProperties(props);
        return provider;
    }

    private static HikariDataSource memoryStubPool(String poolName, String dbName, int maxPoolSize, boolean readOnly) {
        HikariConfig cfg = new HikariConfig();
        cfg.setPoolName(poolName);
        cfg.setDriverClassName("org.h2.Driver");
        cfg.setJdbcUrl("jdbc:h2:mem:" + dbName
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1");
        cfg.setUsername("sa");
        cfg.setPassword("");
        cfg.setMaximumPoolSize(maxPoolSize);
        cfg.setMinimumIdle(0);
        cfg.setReadOnly(readOnly);
        return new HikariDataSource(cfg);
    }
}
