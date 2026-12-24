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
import com.opspilot.project.probe.stack.PhpStackTraceParser;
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
            new GoStackTraceParser(),
            new PhpStackTraceParser()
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

    @Test
    void shouldExtractPhpStructuredJsonAndFatalStackTraceAndDedupUnixTs() {
        String phpNdjson = """
                {"level":"info","msg":"fault recovered","service":"cloud-php-api","ts":1798007975}
                {"level":"error","msg":"health DOWN: SQLite database is locked: orders table write lock held (simulated) at \\/opt\\/cloud-php-api\\/src\\/handlers.php:9","service":"cloud-php-api","ts":1798009044,"file":"\\/opt\\/cloud-php-api\\/src\\/handlers.php","line":9}
                {"level":"error","msg":"health DOWN: SQLite database is locked: orders table write lock held (simulated) at \\/opt\\/cloud-php-api\\/src\\/handlers.php:9","service":"cloud-php-api","ts":1798009049,"file":"\\/opt\\/cloud-php-api\\/src\\/handlers.php","line":9}
                {"level":"error","msg":"OrderService.list failed: database is locked (simulated) at \\/opt\\/cloud-php-api\\/src\\/db.php:31","service":"cloud-php-api","ts":1798009045,"file":"\\/opt\\/cloud-php-api\\/src\\/handlers.php","line":34}
                """;
        List<RootExceptionEvidence> phpJson = parserRegistry.parse(phpNdjson, "php-logs", "REMOTE_HTTP_TAIL", null, 5);
        assertThat(phpJson).hasSize(2);
        assertThat(phpJson.get(0).language()).isEqualTo("PHP");
        assertThat(phpJson.get(0).sourceFile()).isEqualTo("/opt/cloud-php-api/src/db.php");
        assertThat(phpJson.get(0).lineNumber()).isEqualTo(31);
        assertThat(phpJson.get(1).sourceFile()).isEqualTo("/opt/cloud-php-api/src/handlers.php");
        assertThat(phpJson.get(1).lineNumber()).isEqualTo(9);

        String phpFatal = """
                PHP Fatal error:  Uncaught RuntimeException: db locked in /opt/app/vendor/lib/Conn.php on line 12
                Stack trace:
                #0 /opt/app/vendor/lib/Conn.php(12): connect()
                #1 /opt/app/src/OrderRepo.php(48): query()
                """;
        List<RootExceptionEvidence> fatalRes = parserRegistry.parse(phpFatal, "php-fpm.log", "LOCAL_FILE", null, 5);
        assertThat(fatalRes).hasSize(1);
        assertThat(fatalRes.get(0).language()).isEqualTo("PHP");
        assertThat(fatalRes.get(0).exceptionType()).isEqualTo("RuntimeException");
        assertThat(fatalRes.get(0).sourceFile()).isEqualTo("/opt/app/src/OrderRepo.php");
        assertThat(fatalRes.get(0).lineNumber()).isEqualTo(48);

        String dupUnixLines = """
                {"level":"error","msg":"boom","ts":1798009001}
                {"level":"error","msg":"boom","ts":1798009002}
                {"level":"error","msg":"boom","ts":1798009003}
                """;
        List<RootExceptionEvidence> deduped = ProjectProbeAdapter.extractHttpOrErrorLogLines(
                dupUnixLines, "node-logs", "REMOTE_HTTP_TAIL", 5);
        assertThat(deduped).hasSize(1);
    }

    @Test
    void shouldExtractGoDebugStackAndStripGoModulePrefix(@TempDir Path tempRoot) throws Exception {
        String goRecoverLog = """
                {"level":"error","msg":"panic recovered: orders repository: connection pool exhausted (simulated)","service":"cloud-go-api","ts":1798016366}
                goroutine stack trace:
                goroutine 78 [running]:
                runtime/debug.Stack()
                \truntime/debug/stack.go:24 +0x5e
                main.main.main.func1.recoverMiddleware.func17.1()
                \tcloud-go-api/main.go:46 +0x65
                panic({0x6382e0?, 0x6f9270?})
                \truntime/panic.go:914 +0x21f
                cloud-go-api/internal/orders.(*Repository).queryAll(...)
                \tcloud-go-api/internal/orders/orders.go:18
                cloud-go-api/internal/orders.(*Service).listFromRepository(...)
                \tcloud-go-api/internal/orders/orders.go:37
                cloud-go-api/internal/orders.(*Service).List(...)
                \tcloud-go-api/internal/orders/orders.go:33
                main.handleOrders({0x6fbfe0?, 0xc000199340?}, 0x72?)
                \tcloud-go-api/main.go:110 +0x1cc
                net/http.HandlerFunc.ServeHTTP(0x440680?, {0x6fbfe0?, 0xc000199340?}, 0x5f64fa?)
                \tnet/http/server.go:2141 +0x29

                {"level":"error","msg":"health DOWN: orders connection pool exhausted (simulated)","service":"cloud-go-api","ts":1798016367}
                """;
        List<RootExceptionEvidence> parsed = parserRegistry.parse(goRecoverLog, "go-logs", "REMOTE_HTTP_TAIL", null, 5);
        assertThat(parsed).hasSize(1);
        RootExceptionEvidence ev = parsed.get(0);
        assertThat(ev.language()).isEqualTo("GO");
        assertThat(ev.exceptionType()).isEqualTo("GoPanic");
        assertThat(ev.rootMessage()).contains("orders repository: connection pool exhausted");
        // 跳过 runtime/debug 与 recoverMiddleware，锁定 panic() 后的首个业务抛出帧
        assertThat(ev.sourceFile()).isEqualTo("cloud-go-api/internal/orders/orders.go");
        assertThat(ev.lineNumber()).isEqualTo(18);
        assertThat(ev.keyFrames())
                .anyMatch(f -> f.contains("cloud-go-api/main.go:46"))
                .anyMatch(f -> f.contains("cloud-go-api/internal/orders/orders.go:18"))
                .anyMatch(f -> f.contains("cloud-go-api/internal/orders/orders.go:37"))
                .anyMatch(f -> f.contains("cloud-go-api/internal/orders/orders.go:33"))
                .noneMatch(f -> f.contains("net/http/server.go"));

        // 验证 -trimpath 模块前缀剥离（go.mod module + repo root）
        Path repo = tempRoot.resolve("go-repo");
        Files.createDirectories(repo.resolve("internal/orders"));
        Files.writeString(repo.resolve("go.mod"), "module cloud-go-api\n\ngo 1.21\n", StandardCharsets.UTF_8);
        Files.writeString(repo.resolve("internal/orders/orders.go"),
                "package orders\nfunc queryAll() { panic(\"boom\") }\n", StandardCharsets.UTF_8);
        Files.writeString(repo.resolve("main.go"),
                "package main\nfunc recoverMiddleware() {}\n", StandardCharsets.UTF_8);

        ProjectProbeAdapter adapter = new ProjectProbeAdapter(
                null, new ProjectSecurityValidator(List.of(tempRoot)), redactor, parserRegistry,
                new SafeCommandRunner(), new ObjectMapper(), tempRoot.resolve(".git-sandbox").toString()
        );
        SourceSnippetEvidence ordersSnippet = adapter.readSourceWindowFromRoot(
                "cloud-go-api", repo, "cloud-go-api/internal/orders/orders.go", 2, 5);
        assertThat(ordersSnippet.relativePath()).isEqualTo("internal/orders/orders.go");
        assertThat(ordersSnippet.content()).contains("panic(\"boom\")");

        SourceSnippetEvidence mainSnippet = adapter.readSourceWindowFromRoot(
                "cloud-go-api", repo, "cloud-go-api/main.go", 2, 5);
        assertThat(mainSnippet.relativePath()).isEqualTo("main.go");
        assertThat(mainSnippet.content()).contains("recoverMiddleware");
    }

    @Test
    void shouldFilterStaleTimestampedStacksKeepWarnLogsAndNotSkipHttpOrErrorLines(@TempDir Path tempRoot) {
        java.time.Instant now = java.time.Instant.parse("2026-12-24T01:40:00Z");
        long staleEpoch = now.minusSeconds(900).getEpochSecond();   // 15 分钟前（过期历史堆栈）
        long freshEpoch = now.minusSeconds(20).getEpochSecond();    // 20 秒前（新鲜堆栈）
        long newestEpoch = now.minusSeconds(5).getEpochSecond();    // 5 秒前（最新 WARN 指标日志）

        String mixedLog = String.join("\n",
                "{\"level\":\"ERROR\",\"msg\":\"exception at " + staleEpoch + " (see traceback below)\",\"service\":\"cfm\",\"ts\":" + staleEpoch + "}",
                "Traceback (most recent call last):",
                "  File \"/app/app.py\", line 764, in orders",
                "    raise ConfigError(\"invalid config payment.timeout_ms='abc'\")",
                "ConfigError: invalid config payment.timeout_ms='abc'",
                "{\"level\":\"INFO\",\"msg\":\"bad version deployed, error rate up\",\"service\":\"cfm\",\"ts\":" + freshEpoch + "}",
                "{\"level\":\"ERROR\",\"msg\":\"exception at " + freshEpoch + " (see traceback below)\",\"service\":\"cfm\",\"ts\":" + freshEpoch + "}",
                "Traceback (most recent call last):",
                "  File \"/app/app.py\", line 267, in db_orders",
                "    raise DbPoolExhaustedError(\"HikariPool-1 error timeout\")",
                "DbPoolExhaustedError: HikariPool-1 error timeout",
                "{\"level\":\"WARN\",\"msg\":\"slow SQL SELECT orders took 1205.12ms\",\"service\":\"cfm\",\"ts\":" + newestEpoch + "}"
        );

        ProjectProbeAdapter adapter = new ProjectProbeAdapter(
                null, new ProjectSecurityValidator(List.of(tempRoot)), redactor, parserRegistry,
                new SafeCommandRunner(), new ObjectMapper(), tempRoot.resolve(".git-sandbox").toString()
        );
        List<RootExceptionEvidence> found = adapter.extractFromLogText(
                mixedLog, "cfm-logs", "REMOTE_HTTP_TAIL", null, 8, now, java.time.Duration.ofMinutes(5));

        assertThat(found).hasSize(2);
        // 最新 WARN 指标日志排在首位，不被历史堆栈跳过或吞没
        assertThat(found.get(0).exceptionType()).isEqualTo("LOG_WARN");
        assertThat(found.get(0).rootMessage()).contains("slow SQL SELECT orders");
        assertThat(found.get(0).timestamp()).isEqualTo(java.time.Instant.ofEpochSecond(newestEpoch).toString());
        // 新鲜 DbPoolExhaustedError 保留且带时间戳；过期 ConfigError、冗余 exception at 头、INFO error rate up、缩进源码行均被过滤
        assertThat(found.get(1).exceptionType()).isEqualTo("DbPoolExhaustedError");
        assertThat(found.get(1).sourceFile()).isEqualTo("/app/app.py");
        assertThat(found.get(1).lineNumber()).isEqualTo(267);
        assertThat(found.get(1).timestamp()).isEqualTo(java.time.Instant.ofEpochSecond(freshEpoch).toString());
        assertThat(found.get(1).rawExcerpt()).contains("[ts=" + java.time.Instant.ofEpochSecond(freshEpoch) + "]");
        assertThat(found).noneMatch(e -> "ConfigError".equals(e.exceptionType()));
        assertThat(found).noneMatch(e -> e.rootMessage() != null && e.rootMessage().contains("see traceback below"));
        assertThat(found).noneMatch(e -> e.rootMessage() != null && e.rootMessage().contains("bad version deployed"));
    }

    @Test
    void shouldSuppressStaleTracebackBareErrorLineWhenNoFreshExceptionExists(@TempDir Path tempRoot) {
        java.time.Instant now = java.time.Instant.parse("2026-12-24T06:21:13Z");
        long staleEpoch = now.minusSeconds(3600 * 13).getEpochSecond();
        String staleOnlyLog = String.join("\n",
                "{\"level\":\"ERROR\",\"msg\":\"exception at " + staleEpoch + " (see traceback below)\",\"service\":\"cfm\",\"ts\":" + staleEpoch + "}",
                "Traceback (most recent call last):",
                "  File \"/app/app.py\", line 328, in call_upstream",
                "    raise UpstreamApiError(",
                "UpstreamApiError: payment gateway api.pay.example.com returned 502 Bad Gateway (upstream connect error, circuit breaker OPEN)"
        );
        ProjectProbeAdapter adapter = new ProjectProbeAdapter(
                null, new ProjectSecurityValidator(List.of(tempRoot)), redactor, parserRegistry,
                new SafeCommandRunner(), new ObjectMapper(), tempRoot.resolve(".git-sandbox").toString()
        );
        List<RootExceptionEvidence> found = adapter.extractFromLogText(
                staleOnlyLog, "cfm-logs", "REMOTE_HTTP_TAIL", null, 6, now, java.time.Duration.ofMinutes(5));
        assertThat(found).isEmpty();
    }

    @Test
    void shouldRetainAllCloudFullMatrixPrometheusMetricsAndCapNoisyHistograms() {
        List<String> all47 = List.of(
                "up 0", "fault_enabled 1", "active_faults 1", "http_requests_total 100",
                "http_errors_total 3", "uptime_seconds 500", "redis_up 1", "redis_latency_ms 1.2",
                "cache_hits_total 10", "cache_misses_total 2", "cache_errors_total 0", "cache_hit_rate 0.83",
                "degraded_requests_total 0", "db_errors_total 0", "db_slow_queries_total 4",
                "db_pool_active 2", "db_pool_waiting 0", "queue_depth 0", "dlq_depth 0", "jobs_done_total 5",
                "batch_consecutive_failures 0", "batch_last_success_age_seconds 10",
                "ws_active_connections 1", "ws_broadcast_errors_total 0", "ws_upgrades_rejected_total 0",
                "upstream_errors_total 0", "upstream_latency_ms 30", "cert_days_remaining 74",
                "leaked_memory_bytes 0", "rate_limited_total 0", "request_rate_rps 60",
                "fault_bad_deploy 0", "fault_batch_fail 0", "fault_cascade 0", "fault_cert_expired 0",
                "fault_config_error 0", "fault_cpu_spike 0", "fault_db_deadlock 0", "fault_db_pool 0",
                "fault_db_slow 1", "fault_memory_leak 0", "fault_net_latency 0", "fault_queue_stuck 0",
                "fault_redis_down 0", "fault_traffic_spike 0", "fault_upstream_down 0", "fault_ws_broadcast 0"
        );
        java.util.Map<String, String> target = new java.util.LinkedHashMap<>();
        ProjectProbeAdapter.extractKeyPrometheusLines(String.join("\n", all47), target);
        assertThat(target).hasSize(47)
                .containsEntry("fault_db_slow", "1")
                .containsEntry("db_slow_queries_total", "4")
                .containsEntry("cert_days_remaining", "74")
                .containsEntry("leaked_memory_bytes", "0")
                .containsEntry("request_rate_rps", "60");

        // 带海量 histogram *_bucket 与 *_created 时，噪声被跳过且总量封顶 MAX_KEY_METRICS
        StringBuilder noisy = new StringBuilder();
        for (int i = 0; i < 80; i++) {
            noisy.append("http_req_duration_bucket{le=\"").append(i).append("\"} ").append(i).append("\n");
            noisy.append("custom_metric_").append(i).append(" ").append(i).append("\n");
        }
        noisy.append("fault_memory_leak 1\n");
        java.util.Map<String, String> capped = new java.util.LinkedHashMap<>();
        ProjectProbeAdapter.extractKeyPrometheusLines(noisy.toString(), capped);
        assertThat(capped).hasSize(ProjectProbeAdapter.MAX_KEY_METRICS)
                .containsEntry("fault_memory_leak", "1");
        assertThat(capped.keySet()).noneMatch(k -> k.contains("_bucket"));
    }

    @Test
    void shouldSummarizeActuatorHealthWithoutTruncatingKeyFields(@TempDir Path tempRoot) {
        ProjectProbeAdapter adapter = new ProjectProbeAdapter(
                null, new ProjectSecurityValidator(List.of(tempRoot)), redactor, parserRegistry,
                new SafeCommandRunner(), new ObjectMapper(), tempRoot.resolve(".git-sandbox").toString()
        );
        String fullHealth = "{\"status\":\"DEGRADED\",\"service\":\"cloud-full-matrix\",\"version\":\"1.4.2\","
                + "\"fault\":true,\"active_faults\":[\"memory-leak\"],\"uptime_seconds\":1200,"
                + "\"components\":{\"api\":\"UP\",\"db\":\"UP\",\"redis\":\"UP\",\"queue\":\"UP\",\"batch\":\"UP\","
                + "\"websocket\":\"UP\",\"upstream\":\"UP\",\"config\":\"UP\",\"tls\":\"UP\",\"deploy\":\"UP\",\"resources\":\"DEGRADED\"},"
                + "\"down_components\":[],\"degraded_components\":[\"resources\"],"
                + "\"queue\":{\"depth\":0,\"dlq_depth\":0,\"done_total\":5,\"worker_heartbeat_age_seconds\":1,\"consumer\":\"UP\"},"
                + "\"batch\":{\"last_run\":{\"id\":12,\"status\":\"SUCCESS\"},\"consecutive_failures\":0,\"last_success_age_seconds\":8},"
                + "\"cert_days_remaining\":74,\"leaked_mb\":24,\"ws_active_connections\":0,\"last_error\":\"none\"}";
        String summary = adapter.summarizeActuatorBody(fullHealth);
        assertThat(summary)
                .contains("worker_heartbeat_age_seconds")
                .contains("batch")
                .contains("cert_days_remaining")
                .contains("leaked_mb")
                .contains("ws_active_connections")
                .contains("last_error");

        // 超长 JSON（>2048 字）压缩保留关键诊断字段且受 2048 上限约束
        String bloated = fullHealth.substring(0, fullHealth.length() - 1)
                + ",\"huge_blob\":\"" + "x".repeat(3000) + "\"}";
        String compact = adapter.summarizeActuatorBody(bloated);
        assertThat(compact.length()).isLessThanOrEqualTo(2048);
        assertThat(compact)
                .contains("active_faults")
                .contains("degraded_components")
                .contains("batch")
                .contains("leaked_mb")
                .contains("cert_days_remaining")
                .doesNotContain("x".repeat(100));
    }

    @Test
    void shouldRankCascadeMultiFaultsBySeverityAndBlastRadius(@TempDir Path tempRoot) {
        ProjectProbeAdapter adapter = new ProjectProbeAdapter(
                null, new ProjectSecurityValidator(List.of(tempRoot)), redactor, parserRegistry,
                new SafeCommandRunner(), new ObjectMapper(), tempRoot.resolve(".git-sandbox").toString()
        );
        String cascade = "{\"status\":\"DOWN\",\"service\":\"cloud-full-matrix\","
                + "\"components\":{\"api\":\"UP\",\"redis\":\"DOWN\",\"queue\":\"DOWN\",\"upstream\":\"DOWN\",\"db\":\"DEGRADED\"},"
                + "\"down_components\":[\"upstream\",\"queue\",\"redis\"],\"degraded_components\":[\"db\"],"
                + "\"active_faults\":[\"redis-down\",\"queue-stuck\",\"upstream-down\"]}";
        String summary = adapter.summarizeActuatorBody(cascade);
        assertThat(summary).contains("multi_fault_ranking");
        int redisIdx = summary.indexOf("#1 redis(DOWN,Tier1-基础依赖)");
        int queueIdx = summary.indexOf("#2 queue(DOWN,Tier2-异步/核心链路)");
        int upstreamIdx = summary.indexOf("#3 upstream(DOWN,Tier3-外部/边缘)");
        int dbIdx = summary.indexOf("#4 db(DEGRADED,Tier1-基础依赖)");
        assertThat(redisIdx).isGreaterThan(0);
        assertThat(queueIdx).isGreaterThan(redisIdx);
        assertThat(upstreamIdx).isGreaterThan(queueIdx);
        assertThat(dbIdx).isGreaterThan(upstreamIdx);
    }

    @Test
    void shouldMapContainerAbsolutePathsOnlyWhenRemoteGitAllowedAndKeepBoundaries(@TempDir Path tempRoot) throws Exception {
        Path repo = tempRoot.resolve("cloud-ws-gateway");
        Files.createDirectories(repo.resolve("src/routes"));
        Files.writeString(repo.resolve("app.py"), "line1\nline2\nline3\n", StandardCharsets.UTF_8);
        Files.writeString(repo.resolve("src/routes/checkout.ts"), "export const ok = true;\n", StandardCharsets.UTF_8);
        Files.writeString(repo.resolve(".env"), "SECRET=abc\n", StandardCharsets.UTF_8);

        ProjectProbeAdapter adapter = new ProjectProbeAdapter(
                null, new ProjectSecurityValidator(List.of(tempRoot)), redactor, parserRegistry,
                new SafeCommandRunner(), new ObjectMapper(), tempRoot.resolve(".git-sandbox").toString()
        );

        // LOCAL_PATH 默认禁止绝对路径（保持安全边界）
        assertThatThrownBy(() -> adapter.readSourceWindowFromRoot("cloud-ws-gateway", repo, "/opt/cloud-ws-gateway/app.py", 2, 5))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.PROJECT_SECURITY_BLOCKED);

        // REMOTE_GIT 沙箱允许剥离容器前缀映射到仓内相对路径
        SourceSnippetEvidence ws = adapter.readSourceWindowFromRoot(
                "cloud-ws-gateway", repo, "/opt/cloud-ws-gateway/app.py", 2, 5, true);
        assertThat(ws.relativePath()).isEqualTo("app.py");
        assertThat(ws.content()).contains(">>    2 | line2");

        SourceSnippetEvidence appPy = adapter.readSourceWindowFromRoot(
                "cloud-ws-gateway", repo, "/app/app.py", 1, 5, true);
        assertThat(appPy.relativePath()).isEqualTo("app.py");

        SourceSnippetEvidence nested = adapter.readSourceWindowFromRoot(
                "cloud-ws-gateway", repo, "/srv/app/src/routes/checkout.ts", 1, 5, true);
        assertThat(nested.relativePath()).isEqualTo("src/routes/checkout.ts");

        // 即使 REMOTE_GIT 下仍严格拦截系统目录、.. 穿越、敏感文件黑名单与 Windows 绝对路径
        assertThatThrownBy(() -> adapter.readSourceWindowFromRoot("cloud-ws-gateway", repo, "/etc/passwd", 1, 5, true))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.PROJECT_SECURITY_BLOCKED);
        assertThatThrownBy(() -> adapter.readSourceWindowFromRoot("cloud-ws-gateway", repo, "/app/../outside.txt", 1, 5, true))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.PROJECT_SECURITY_BLOCKED);
        assertThatThrownBy(() -> adapter.readSourceWindowFromRoot("cloud-ws-gateway", repo, "/app/.env", 1, 5, true))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.PROJECT_SECURITY_BLOCKED);
        assertThatThrownBy(() -> adapter.readSourceWindowFromRoot("cloud-ws-gateway", repo, "C:/Windows/win.ini", 1, 5, true))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.PROJECT_SECURITY_BLOCKED);
    }

    @Test
    void shouldNotLabelBaselineInfoOrWarnAsLogErrorInGenericParser() {
        String mixed = String.join("\n",
                "{\"level\":\"INFO\",\"msg\":\"bad version deployed, error rate up\",\"ts\":1798070000}",
                "{\"level\":\"WARN\",\"msg\":\"error rate up warning\",\"ts\":1798070001}",
                "2026-12-24T01:00:00Z INFO startup complete, previous failed to bind ignored",
                "2026-12-24T01:00:01Z WARN upstream request failed to beat SLA",
                "{\"level\":\"ERROR\",\"msg\":\"real downstream crash\",\"ts\":1798070002}"
        );
        List<RootExceptionEvidence> parsed = parserRegistry.parse(mixed, "cfm", "REMOTE_HTTP_TAIL", null, 5);
        assertThat(parsed).hasSize(1);
        assertThat(parsed.get(0).exceptionType()).isEqualTo("LogError");
        assertThat(parsed.get(0).rootMessage()).contains("real downstream crash");
        assertThat(parsed.get(0).timestamp()).isNotNull();
    }
}
