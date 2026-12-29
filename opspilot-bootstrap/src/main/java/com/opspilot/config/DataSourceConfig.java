package com.opspilot.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;

/**
 * 控制面 / 数据面(靶场) / 探针面 / 知识面(PG) 四连接池物理隔离配置
 */
@Configuration
@Profile("!standalone")
public class DataSourceConfig {

    // ==================== 1. 控制面主库 (MySQL: opspilot) ====================

    @Bean
    @Primary
    @ConfigurationProperties("spring.datasource")
    public DataSourceProperties opspilotDataSourceProperties() {
        return new DataSourceProperties();
    }

    @Bean(name = "opspilotDataSource")
    @Primary
    @ConfigurationProperties("spring.datasource.hikari")
    public HikariDataSource opspilotDataSource(DataSourceProperties properties) {
        return properties.initializeDataSourceBuilder()
                .type(HikariDataSource.class)
                .build();
    }

    @Bean(name = "opspilotJdbcTemplate")
    @Primary
    public JdbcTemplate opspilotJdbcTemplate(@Qualifier("opspilotDataSource") DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    @Bean(name = "opspilotTransactionManager")
    @Primary
    public PlatformTransactionManager opspilotTransactionManager(
            @Qualifier("opspilotDataSource") DataSource dataSource) {
        return new DataSourceTransactionManager(dataSource);
    }

    // ==================== 2. 数据面靶场库 (MySQL: opspilot_sim, 故意极小池) ====================

    @Bean(name = "simulatorTargetDataSource")
    public HikariDataSource simulatorTargetDataSource(
            @Value("${opspilot.simulator.db.url}") String url,
            @Value("${opspilot.simulator.db.username}") String username,
            @Value("${opspilot.simulator.db.password}") String password,
            @Value("${opspilot.simulator.db.max-pool-size:5}") int maxPoolSize) {
        HikariConfig config = new HikariConfig();
        config.setPoolName("opspilot-sim-target-pool");
        config.setDriverClassName("com.mysql.cj.jdbc.Driver");
        config.setJdbcUrl(url);
        config.setUsername(username);
        config.setPassword(password);
        config.setMaximumPoolSize(maxPoolSize);
        config.setMinimumIdle(2);
        // 短超时：打满连接池时快速失败，不拖死调用线程
        config.setConnectionTimeout(2000);
        return new HikariDataSource(config);
    }

    @Bean(name = "simulatorJdbcTemplate")
    public JdbcTemplate simulatorJdbcTemplate(
            @Qualifier("simulatorTargetDataSource") DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    // ==================== 3. 探针面独立只读池 (MySQL: opspilot_sim, 查 PROCESSLIST) ====================

    @Bean(name = "probeDataSource")
    public HikariDataSource probeDataSource(
            @Value("${opspilot.simulator.db.url}") String url,
            @Value("${opspilot.simulator.db.username}") String username,
            @Value("${opspilot.simulator.db.password}") String password,
            @Value("${opspilot.simulator.probe.max-pool-size:3}") int maxPoolSize) {
        HikariConfig config = new HikariConfig();
        config.setPoolName("opspilot-probe-pool");
        config.setDriverClassName("com.mysql.cj.jdbc.Driver");
        config.setJdbcUrl(url);
        config.setUsername(username);
        config.setPassword(password);
        config.setMaximumPoolSize(maxPoolSize);
        config.setMinimumIdle(1);
        config.setConnectionTimeout(3000);
        config.setReadOnly(true);
        return new HikariDataSource(config);
    }

    @Bean(name = "probeJdbcTemplate")
    public JdbcTemplate probeJdbcTemplate(@Qualifier("probeDataSource") DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    // ==================== 4. 知识面向量库 (PostgreSQL: opspilot_rag) ====================

    @Bean(name = "pgRagDataSource")
    public HikariDataSource pgRagDataSource(
            @Value("${opspilot.rag.pg.url}") String url,
            @Value("${opspilot.rag.pg.username}") String username,
            @Value("${opspilot.rag.pg.password}") String password) {
        HikariConfig config = new HikariConfig();
        config.setPoolName("opspilot-pg-rag-pool");
        config.setDriverClassName("org.postgresql.Driver");
        config.setJdbcUrl(url);
        config.setUsername(username);
        config.setPassword(password);
        config.setMaximumPoolSize(8);
        config.setMinimumIdle(2);
        config.setConnectionTimeout(5000);
        return new HikariDataSource(config);
    }

    @Bean(name = "pgRagJdbcTemplate")
    public JdbcTemplate pgRagJdbcTemplate(@Qualifier("pgRagDataSource") DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    @Bean(name = "pgRagTransactionManager")
    public PlatformTransactionManager pgRagTransactionManager(
            @Qualifier("pgRagDataSource") DataSource dataSource) {
        return new DataSourceTransactionManager(dataSource);
    }
}
