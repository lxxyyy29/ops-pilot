package com.opspilot.project.probe;

import com.opspilot.notify.NotifyCrypto;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 1.3.0 私有仓库令牌安全单测：
 * 1. 令牌经 GIT_CONFIG_* 环境变量注入 http.extraHeader，不出现在命令参数形态里；
 * 2. 无令牌时只设 GIT_TERMINAL_PROMPT=0（防 git 挂起等输入）；
 * 3. 令牌落库形态为 AES-256-GCM 密文（v1: 前缀），密文不含明文且可解密往返。
 */
class ProjectGitTokenEnvTest {

    @Test
    void tokenInjectedViaEnvHeaderNotPlaintext() {
        Map<String, String> env = ProjectProbeAdapter.gitCredentialEnv("ghp_secret_token_123");
        assertThat(env).containsEntry("GIT_TERMINAL_PROMPT", "0");
        assertThat(env).containsEntry("GIT_CONFIG_COUNT", "1");
        assertThat(env).containsEntry("GIT_CONFIG_KEY_0", "http.extraHeader");
        String header = env.get("GIT_CONFIG_VALUE_0");
        assertThat(header).startsWith("Authorization: Basic ");
        // 头里只有 base64(x-access-token:<token>)，不含明文令牌本身
        assertThat(header).doesNotContain("ghp_secret_token_123");
        String decoded = new String(
                Base64.getDecoder().decode(header.substring("Authorization: Basic ".length())),
                StandardCharsets.UTF_8);
        assertThat(decoded).isEqualTo("x-access-token:ghp_secret_token_123");
    }

    @Test
    void noTokenOnlyDisablesTerminalPrompt() {
        assertThat(ProjectProbeAdapter.gitCredentialEnv(null))
                .containsExactly(Map.entry("GIT_TERMINAL_PROMPT", "0"));
        assertThat(ProjectProbeAdapter.gitCredentialEnv("  "))
                .containsExactly(Map.entry("GIT_TERMINAL_PROMPT", "0"));
    }

    @Test
    void tokenCiphertextRoundtripWithoutPlaintext() {
        NotifyCrypto crypto = new NotifyCrypto("unit-test-encryption-key", "fallback-jwt-secret-32-bytes!!");
        String cipher = crypto.encrypt("ghp_secret_token_123");
        assertThat(cipher).startsWith("v1:");
        assertThat(cipher).doesNotContain("ghp_secret_token_123");
        assertThat(crypto.decrypt(cipher)).isEqualTo("ghp_secret_token_123");
        // 同一明文两次加密密文不同（随机 IV）
        assertThat(crypto.encrypt("ghp_secret_token_123")).isNotEqualTo(cipher);
    }
}
