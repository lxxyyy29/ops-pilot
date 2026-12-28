package com.opspilot.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.Result;
import com.opspilot.common.trace.TraceContext;
import com.opspilot.security.ApiKeyAuthenticationFilter;
import com.opspilot.security.JwtAuthenticationFilter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * Spring Security 无状态 JWT 鉴权、RBAC 权限矩阵与环境变量化 CORS 配置。
 * 角色层级：VIEWER（只读） < ONCALL_SRE（诊断/HITL审批/项目读写） < ADMIN（靶场/熔断重置/全量管理）。
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final ApiKeyAuthenticationFilter apiKeyAuthenticationFilter;
    private final ObjectMapper objectMapper;
    private final String corsAllowedOrigins;

    public SecurityConfig(
            JwtAuthenticationFilter jwtAuthenticationFilter,
            ApiKeyAuthenticationFilter apiKeyAuthenticationFilter,
            ObjectMapper objectMapper,
            @Value("${opspilot.security.cors.allowed-origins:http://127.0.0.1:5173,http://localhost:5173}") String corsAllowedOrigins) {
        this.jwtAuthenticationFilter = jwtAuthenticationFilter;
        this.apiKeyAuthenticationFilter = apiKeyAuthenticationFilter;
        this.objectMapper = objectMapper;
        this.corsAllowedOrigins = corsAllowedOrigins;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable)
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(eh -> eh
                        .authenticationEntryPoint((req, resp, ex) -> writeJsonError(resp, 401, 40100, "未登录或登录已过期"))
                        .accessDeniedHandler((req, resp, ex) -> writeJsonError(resp, 403, 40300, "当前角色无权执行该操作"))
                )
                .authorizeHttpRequests(auth -> auth
                        // 错误分发与 SSE 异步完成分发已在首次请求鉴权过；放行避免 /error 被二次拦截成 401、避免 SSE 完成时报 AccessDenied
                        .dispatcherTypeMatchers(DispatcherType.ERROR, DispatcherType.ASYNC).permitAll()
                        // 放行健康检查、/error、登录与带 HMAC 签名的告警 Webhook
                        .requestMatchers("/error", "/actuator/health", "/actuator/health/**", "/api/auth/login").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/alerts/ingest").permitAll()
                        // IM 卡片内审批回调（内部强制校验渠道密钥签名 + 时间戳防重放 + 审批人白名单 + 双表 CAS）
                        .requestMatchers(HttpMethod.POST, "/api/notify/callbacks/**").permitAll()

                        // 本机自动发现仅限 ONCALL_SRE / ADMIN（需排在 GET /api/projects/** 之前）
                        .requestMatchers(HttpMethod.GET, "/api/projects/discover-local").hasAnyRole("ONCALL_SRE", "ADMIN")

                        // 只读查询与 SSE 流：VIEWER / ONCALL_SRE / ADMIN
                        .requestMatchers(HttpMethod.GET,
                                "/api/auth/me",
                                "/api/tickets/**",
                                "/api/evidence/**",
                                "/api/ingest/signals",
                                "/api/ingest/sources",
                                "/api/projects/**",
                                "/api/kb/**",
                                "/api/governance/status",
                                "/api/simulator/status",
                                "/api/targets/ragent/status"
                        ).hasAnyRole("VIEWER", "ONCALL_SRE", "ADMIN")

                        // HITL 审批、手动诊断、项目维护与知识库写入：ONCALL_SRE / ADMIN
                        .requestMatchers(HttpMethod.POST,
                                "/api/tickets/*/actions/*/decision",
                                "/api/tickets/*/postmortem/push",
                                "/api/tickets/*/action-items",
                                "/api/tickets/*/action-items/from-postmortem",
                                "/api/projects/discover",
                                "/api/projects/probe-url",
                                "/api/projects",
                                "/api/projects/*/diagnose",
                                "/api/kb/docs",
                                "/api/ingest/**",
                                "/api/targets/ragent/diagnose"
                        ).hasAnyRole("ONCALL_SRE", "ADMIN")
                        .requestMatchers(HttpMethod.PATCH, "/api/action-items/**").hasAnyRole("ONCALL_SRE", "ADMIN")
                        .requestMatchers(HttpMethod.PUT, "/api/projects/**").hasAnyRole("ONCALL_SRE", "ADMIN")
                        .requestMatchers(HttpMethod.DELETE, "/api/projects/**").hasRole("ADMIN")

                        // 高危故障靶场、熔断器重置与 API Key 管理/审计：仅 ADMIN
                        .requestMatchers("/api/simulator/fault/**", "/api/governance/circuit/reset", "/api/admin/**").hasRole("ADMIN")

                        .anyRequest().authenticated()
                )
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(apiKeyAuthenticationFilter, JwtAuthenticationFilter.class);

        return http.build();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();
        List<String> origins = Arrays.stream(corsAllowedOrigins.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty() && !"*".equals(s))
                .toList();
        config.setAllowedOrigins(origins);
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("Authorization", "Content-Type", "Last-Event-ID", "X-OpsPilot-Signature", "X-OpsPilot-Api-Key"));
        config.setExposedHeaders(List.of("X-Accel-Buffering"));
        config.setAllowCredentials(true);
        config.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }

    private void writeJsonError(HttpServletResponse response, int httpStatus, int code, String message) throws IOException {
        response.setStatus(httpStatus);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(objectMapper.writeValueAsString(new Result<>(code, message, null, TraceContext.getTraceId(), System.currentTimeMillis())));
    }
}
