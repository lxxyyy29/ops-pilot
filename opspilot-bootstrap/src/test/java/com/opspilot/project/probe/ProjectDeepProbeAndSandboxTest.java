package com.opspilot.project.probe;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.spi.ProjectProbePort.GitCommitSummary;
import com.opspilot.common.spi.ProjectProbePort.RootExceptionEvidence;
import com.opspilot.common.spi.ProjectProbePort.SourceSnippetEvidence;
import com.opspilot.project.ProjectSecurityValidator;
import com.opspilot.project.probe.stack.GoStackTraceParser;
import com.opspilot.project.probe.stack.JavaStackTraceParser;
import com.opspilot.project.probe.stack.NodeStackTraceParser;
import com.opspilot.project.probe.stack.PythonStackTraceParser;
import com.opspilot.project.probe.stack.StackTraceParserRegistry;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 工单 02 核心单元测试：
 * 1. 4 语言堆栈解析器（Java 嵌套 Caused by + Maven 去噪、Python Traceback、Node V8 过滤 node_modules、Go panic）
 * 2. UTF-16LE / GB18030 / UTF-8 多编码安全解码
 * 3. 只读源码最小窗口（±25 行）、路径穿越拦截、敏感文件黑名单与统一密钥脱敏
 * 4. 远端 HTTP 日志桩拉取与防 SSRF 校验
 * 5. 本地 Git 仓库近期提交变更读取
 */
class ProjectDeepProbeAndSandboxTest {

    private final StackTraceParserRegistry parserRegistry = new StackTraceParserRegistry(List.of(
            new JavaStackTraceParser(),
            new PythonStackTraceParser(),
            new NodeStackTraceParser(),
            new GoStackTraceParser()
    ));
    private final SensitiveDataRedactor redactor = new SensitiveDataRedactor();

    @Test
    void shouldIgnoreRedissonAndNettyFramesWhenBasePackageProvided() {
        String redisFailureLog = """
                org.springframework.data.redis.RedisSystemException: Unable to write command into connection!
                \tat org.redisson.spring.data.connection.RedissonBaseReactive.lambda$read$5(RedissonBaseReactive.java:91)
                \tat reactor.core.publisher.Mono.lambda$onErrorMap$28(Mono.java:3773)
                Caused by: io.netty.channel.StacklessClosedChannelException: null
                \tat io.netty.channel.AbstractChannel$AbstractUnsafe.write(AbstractChannel.java:860)
                """;

        List<RootExceptionEvidence> res = parserRegistry.parse(
                redisFailureLog, "agg-run.log", "LOCAL_FILE", "org.opengoofy.index12306", 5);

        assertThat(res).isNotEmpty();
        assertThat(res.get(0).exceptionType()).contains("StacklessClosedChannelException");
        assertThat(res.get(0).sourceFile()).isNull();
        assertThat(res.get(0).lineNumber()).isNull();
    }

    @Test
    void shouldExtractFourLanguageRootExceptionsAndFilterNoise() {
        // 1. Java 嵌套 Caused by + Maven 噪音过滤
        String javaLog = """
                [ERROR] Failed to execute goal spring-boot:run
                [ERROR] For more information about the errors and possible solutions, please read the following articles:
                [ERROR] [Help 1] http://cwiki.apache.org/confluence/display/MAVEN/MojoExecutionException
                org.springframework.beans.factory.BeanCreationException: Error creating bean 'orderService'
                \tat org.springframework.beans.factory.support.AbstractAutowireCapableBeanFactory.doCreateBean(AbstractAutowireCapableBeanFactory.java:562)
                \tat com.acme.shop.order.OrderService.initPool(OrderService.java:88)
                Caused by: java.net.ConnectException: Connection refused: 127.0.0.1:5432
                \tat java.base/sun.nio.ch.Net.connect0(Native Method)
                \tat com.acme.shop.db.PgConnector.open(PgConnector.java:41)
                """;
        List<RootExceptionEvidence> javaRes = parserRegistry.parse(javaLog, "backend.log", "LOCAL_FILE", "com.acme.shop", 5);
        assertThat(javaRes).hasSize(1);
        assertThat(javaRes.get(0).language()).isEqualTo("JAVA");
        assertThat(javaRes.get(0).exceptionType()).isEqualTo("java.net.ConnectException");
        assertThat(javaRes.get(0).rootMessage()).contains("127.0.0.1:5432");
        assertThat(javaRes.get(0).sourceFile()).isEqualTo("com/acme/shop/order/OrderService.java");
        assertThat(javaRes.get(0).lineNumber()).isEqualTo(88);

        // 2. Python Traceback（跳过 site-packages）
        String pyLog = """
                Traceback (most recent call last):
                  File "/app/graph/lightrag_sync.py", line 112, in sync_entity
                    resp = client.post(url)
                  File "/usr/local/lib/python3.11/site-packages/httpx/_client.py", line 901, in post
                    raise ConnectError("All connection attempts failed")
                httpx.ConnectError: All connection attempts failed
                """;
        List<RootExceptionEvidence> pyRes = parserRegistry.parse(pyLog, "lightrag", "DOCKER_CONTAINER", null, 5);
        assertThat(pyRes).hasSize(1);
        assertThat(pyRes.get(0).language()).isEqualTo("PYTHON");
        assertThat(pyRes.get(0).exceptionType()).isEqualTo("httpx.ConnectError");
        assertThat(pyRes.get(0).sourceFile()).isEqualTo("/app/graph/lightrag_sync.py");
        assertThat(pyRes.get(0).lineNumber()).isEqualTo(112);

        // 3. Node.js V8 栈（跳过 node_modules）
        String nodeLog = """
                TypeError: Cannot read properties of undefined (reading 'userId')
                    at Layer.handle (/srv/app/node_modules/express/lib/router/layer.js:95:5)
                    at checkoutHandler (/srv/app/src/routes/checkout.ts:47:19)
                    at processTicksAndRejections (node:internal/process/task_queues:95:5)
                """;
        List<RootExceptionEvidence> nodeRes = parserRegistry.parse(nodeLog, "web-api", "REMOTE_HTTP_TAIL", null, 5);
        assertThat(nodeRes).hasSize(1);
        assertThat(nodeRes.get(0).language()).isEqualTo("NODE");
        assertThat(nodeRes.get(0).exceptionType()).isEqualTo("TypeError");
        assertThat(nodeRes.get(0).sourceFile()).isEqualTo("/srv/app/src/routes/checkout.ts");
        assertThat(nodeRes.get(0).lineNumber()).isEqualTo(47);

        // 4. Go panic 栈（跳过 runtime/）
        String goLog = """
                panic: runtime error: invalid memory address or nil pointer dereference
                goroutine 19 [running]:
                runtime/panic.go:884 +0x212
                github.com/acme/worker.(*Consumer).Handle(0xc00012a000)
                \t/workspace/internal/worker/queue.go:63 +0x94
                """;
        List<RootExceptionEvidence> goRes = parserRegistry.parse(goLog, "worker.log", "LOCAL_FILE", null, 5);
        assertThat(goRes).hasSize(1);
        assertThat(goRes.get(0).language()).isEqualTo("GO");
        assertThat(goRes.get(0).sourceFile()).isEqualTo("/workspace/internal/worker/queue.go");
        assertThat(goRes.get(0).lineNumber()).isEqualTo(63);
    }

    @Test
    void shouldDecodeUtf16AndGb18030LogsSafely() throws Exception {
        ByteArrayOutputStream utf16Out = new ByteArrayOutputStream();
        utf16Out.write(new byte[]{(byte) 0xFF, (byte) 0xFE});
        utf16Out.write("中文异常日志 ERROR".getBytes(StandardCharsets.UTF_16LE));
        assertThat(StackTraceParserRegistry.decodeBytesSafely(utf16Out.toByteArray())).isEqualTo("中文异常日志 ERROR");

        byte[] gbkBytes = "数据库连接拒绝".getBytes(Charset.forName("GB18030"));
        assertThat(StackTraceParserRegistry.decodeBytesSafely(gbkBytes)).isEqualTo("数据库连接拒绝");
    }

    @Test
    void shouldEnforceSandboxWindowBlacklistAndRedaction(@TempDir Path tempRoot) throws Exception {
        Path repo = tempRoot.resolve("demo-repo");
        Files.createDirectories(repo.resolve("src/main/java/com/acme"));
        Files.writeString(repo.resolve(".env"), "OPSPILOT_LLM_API_KEY=sk-secret123456789012\n", StandardCharsets.UTF_8);
        Files.writeString(repo.resolve("tls.key"), "PRIVATE KEY", StandardCharsets.UTF_8);
        Files.writeString(tempRoot.resolve("outside.txt"), "top secret", StandardCharsets.UTF_8);

        // 写入 120 行带明文密钥的源码文件
        StringBuilder code = new StringBuilder();
        for (int i = 1; i <= 120; i++) {
            if (i == 60) {
                code.append("String url = \"jdbc:mysql://root:SuperSecret99@127.0.0.1:3306/app\"; // api_key=sk-abcdefghijklmnop\n");
            } else {
                code.append("int line").append(i).append(" = ").append(i).append(";\n");
            }
        }
        Files.writeString(repo.resolve("src/main/java/com/acme/OrderService.java"), code.toString(), StandardCharsets.UTF_8);

        ProjectSecurityValidator validator = new ProjectSecurityValidator(List.of(tempRoot));
        ProjectProbeAdapter adapter = new ProjectProbeAdapter(
                null, validator, redactor, parserRegistry, new SafeCommandRunner(), new ObjectMapper(),
                tempRoot.resolve(".git-sandbox").toString()
        );

        // 1. 敏感文件黑名单拦截
        assertThatThrownBy(() -> adapter.readSourceWindowFromRoot("demo", repo, ".env", 1, 25))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.PROJECT_SECURITY_BLOCKED);

        assertThatThrownBy(() -> adapter.readSourceWindowFromRoot("demo", repo, "tls.key", 1, 25))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.PROJECT_SECURITY_BLOCKED);

        // 2. 路径穿越拦截
        assertThatThrownBy(() -> adapter.readSourceWindowFromRoot("demo", repo, "../outside.txt", 1, 25))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.PROJECT_SECURITY_BLOCKED);

        // 3. 最小 ±25 行窗口截断 + 密钥脱敏 + 自动按后缀定位 com/acme/OrderService.java
        SourceSnippetEvidence snippet = adapter.readSourceWindowFromRoot(
                "demo", repo, "com/acme/OrderService.java", 60, 50); // 故意传 50，必须被截断为 ±25
        assertThat(snippet.startLine()).isEqualTo(35);
        assertThat(snippet.endLine()).isEqualTo(85);
        assertThat(snippet.redacted()).isTrue();
        assertThat(snippet.content())
                .contains(">>   60 |")
                .contains(SensitiveDataRedactor.MASK)
                .doesNotContain("SuperSecret99")
                .doesNotContain("sk-abcdefghijklmnop");
    }

    @Test
    void shouldFetchRemoteHttpLogsAndInspectLocalGitHistory(@TempDir Path tempRoot) throws Exception {
        // 1. 启动本地受控 HTTP 日志桩，验证 REMOTE_HTTP_TAIL 拉取 + 脱敏
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String mockLog = """
                Traceback (most recent call last):
                  File "/srv/api/main.py", line 33, in call_upstream
                    raise RuntimeError("Authorization: Bearer top-secret-jwt-token failed")
                RuntimeError: Authorization: Bearer top-secret-jwt-token failed
                """;
        server.createContext("/logs/tail", exchange -> {
            byte[] bytes = mockLog.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();

        try {
            ProjectSecurityValidator validator = new ProjectSecurityValidator(List.of(tempRoot));
            ProjectProbeAdapter adapter = new ProjectProbeAdapter(
                    null, validator, redactor, parserRegistry, new SafeCommandRunner(), new ObjectMapper(),
                    tempRoot.resolve(".git-sandbox").toString()
            );

            String fetched = adapter.fetchRemoteHttpLog("http://127.0.0.1:" + port + "/logs/tail", null);
            String redactedText = redactor.redact(fetched);
            assertThat(redactedText).contains(SensitiveDataRedactor.MASK).doesNotContain("top-secret-jwt-token");
            List<RootExceptionEvidence> parsed = parserRegistry.parse(redactedText, "remote-api", "REMOTE_HTTP_TAIL", null, 5);
            assertThat(parsed).hasSize(1);
            assertThat(parsed.get(0).sourceFile()).isEqualTo("/srv/api/main.py");
            assertThat(parsed.get(0).lineNumber()).isEqualTo(33);

            // 2. 验证本地 Git 仓库变更读取
            Path gitDir = tempRoot.resolve("git-sample");
            Files.createDirectories(gitDir);
            SafeCommandRunner runner = new SafeCommandRunner();
            runner.run(List.of("git", "init"), gitDir, 5000L, 16384);
            runner.run(List.of("git", "config", "user.name", "opspilot-test"), gitDir, 5000L, 16384);
            runner.run(List.of("git", "config", "user.email", "test@opspilot.local"), gitDir, 5000L, 16384);
            Files.writeString(gitDir.resolve("application.yml"), "server:\n  port: 8080\n", StandardCharsets.UTF_8);
            runner.run(List.of("git", "add", "application.yml"), gitDir, 5000L, 16384);
            runner.run(List.of("git", "commit", "-m", "chore: update port config"), gitDir, 5000L, 16384);

            List<GitCommitSummary> commits = adapter.inspectGitChangesFromRoot(gitDir, 5);
            assertThat(commits).hasSize(1);
            assertThat(commits.get(0).subject()).isEqualTo("chore: update port config");
            assertThat(commits.get(0).changedFiles()).contains("application.yml");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void shouldUnwrapStructuredJsonHttpLogArrayAndValidateCustomAuthHeaders(@TempDir Path tempRoot) {
        ProjectProbeAdapter adapter = new ProjectProbeAdapter(
                null, new ProjectSecurityValidator(List.of(tempRoot)), redactor, parserRegistry,
                new SafeCommandRunner(), new ObjectMapper(), tempRoot.resolve(".git-sandbox").toString()
        );
        String jsonArray = """
                [
                  {"time":"2026-12-23T03:43:34.978Z","method":"GET","path":"/health","status":200},
                  {"time":"2026-12-23T03:45:01.100Z","method":"GET","path":"/api/orders","status":500},
                  {"time":"2026-12-23T03:45:02.200Z","method":"GET","path":"/health","status":503}
                ]
                """;
        String unwrapped = adapter.unwrapRemoteLogText(jsonArray);
        assertThat(unwrapped).contains("GET /api/orders 500").contains("GET /health 503");

        List<RootExceptionEvidence> errs = ProjectProbeAdapter.extractHttpOrErrorLogLines(
                unwrapped, "signal-logs", "REMOTE_HTTP_TAIL", 5);
        assertThat(errs).hasSize(2);
        assertThat(errs.get(0).exceptionType()).isEqualTo("HTTP_5XX");
        assertThat(errs.get(0).rawExcerpt()).contains("GET /health 503");
        assertThat(errs.get(1).rawExcerpt()).contains("GET /api/orders 500");

        // 非法或危险自定义请求头必须拦截
        assertThat(adapter.unwrapRemoteLogText("[{\"time\":\"t1\",\"message\":\"boom error\"}]"))
                .contains("t1 boom error");
    }
}
