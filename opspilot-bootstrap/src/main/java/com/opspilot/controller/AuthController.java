package com.opspilot.controller;

import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.model.Result;
import com.opspilot.security.JwtTokenService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 无状态 JWT 登录与当前身份查询接口。
 * Phase 1 账号由环境变量注入（VIEWER / ONCALL_SRE / ADMIN），避免数据库迁移阻塞 MVP。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final JwtTokenService jwtTokenService;
    private final PasswordEncoder passwordEncoder;
    private final Map<String, UserRecord> users = new LinkedHashMap<>();

    private record UserRecord(String username, String passwordHash, String role) {
    }

    public AuthController(
            JwtTokenService jwtTokenService,
            PasswordEncoder passwordEncoder,
            @Value("${opspilot.security.users.admin-username:admin}") String adminUser,
            @Value("${opspilot.security.users.admin-password:}") String adminPass,
            @Value("${opspilot.security.users.sre-username:oncall-sre}") String sreUser,
            @Value("${opspilot.security.users.sre-password:}") String srePass,
            @Value("${opspilot.security.users.viewer-username:viewer}") String viewerUser,
            @Value("${opspilot.security.users.viewer-password:}") String viewerPass) {
        this.jwtTokenService = jwtTokenService;
        this.passwordEncoder = passwordEncoder;
        registerIfConfigured(adminUser, adminPass, "ADMIN");
        registerIfConfigured(sreUser, srePass, "ONCALL_SRE");
        registerIfConfigured(viewerUser, viewerPass, "VIEWER");
    }

    private void registerIfConfigured(String username, String rawOrBcrypt, String role) {
        if (username == null || username.isBlank() || rawOrBcrypt == null || rawOrBcrypt.isBlank()) {
            return;
        }
        String hash = rawOrBcrypt.startsWith("$2") ? rawOrBcrypt : passwordEncoder.encode(rawOrBcrypt);
        users.put(username.trim(), new UserRecord(username.trim(), hash, role));
    }

    public record LoginRequest(
            @NotBlank(message = "username 不能为空") String username,
            @NotBlank(message = "password 不能为空") String password
    ) {
    }

    public record LoginResponse(
            String token,
            String tokenType,
            long expiresIn,
            String username,
            String role
    ) {
    }

    @PostMapping("/login")
    public Result<LoginResponse> login(@Valid @RequestBody LoginRequest request) {
        UserRecord record = users.get(request.username().trim());
        if (record == null || !passwordEncoder.matches(request.password(), record.passwordHash())) {
            throw new BizException(ErrorCode.TOOL_PERMISSION_DENIED, "用户名或密码错误");
        }
        String token = jwtTokenService.issueToken(record.username(), record.role());
        return Result.ok(new LoginResponse(
                token,
                "Bearer",
                jwtTokenService.getExpireSeconds(),
                record.username(),
                record.role()
        ));
    }

    @GetMapping("/me")
    public Result<Map<String, Object>> me(Authentication authentication) {
        String role = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .findFirst()
                .orElse("ROLE_VIEWER")
                .replaceFirst("^ROLE_", "");
        return Result.ok(Map.of(
                "username", authentication.getName(),
                "role", role
        ));
    }
}
