package com.opspilot.project.probe;

import com.opspilot.project.probe.stack.StackTraceParserRegistry;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 安全受控外部命令执行器：
 * - 严禁拼接 shell 字符串（绝不调用 cmd /c 或 sh -c），严格使用 ProcessBuilder 参数数组
 * - 强制执行超时上限与输出字节截断（防止大日志 OOM 或子进程挂死）
 */
@Component
public class SafeCommandRunner {

    public static final int DEFAULT_MAX_BYTES = 131_072; // 128KB

    public record CommandOutput(
            int exitCode,
            boolean timedOut,
            String output,
            String error
    ) {
        public boolean isSuccess() {
            return !timedOut && exitCode == 0;
        }
    }

    public CommandOutput run(List<String> args, Path workingDir, long timeoutMs, int maxBytes) {
        return run(args, workingDir, timeoutMs, maxBytes, Map.of());
    }

    /**
     * 带额外环境变量执行：凭证类敏感值只经环境变量注入（如 git http.extraHeader），
     * 不出现在命令参数里，避免进程列表与日志泄露。
     */
    public CommandOutput run(List<String> args, Path workingDir, long timeoutMs, int maxBytes,
                             Map<String, String> extraEnv) {
        int safeMax = Math.max(4096, Math.min(maxBytes, 524_288));
        long safeTimeout = Math.max(500L, Math.min(timeoutMs, 30_000L));

        ProcessBuilder pb = new ProcessBuilder(args);
        if (extraEnv != null && !extraEnv.isEmpty()) {
            pb.environment().putAll(extraEnv);
        }
        if (workingDir != null) {
            pb.directory(workingDir.toFile());
        }
        pb.redirectErrorStream(true);

        Process process = null;
        try {
            process = pb.start();
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            final Process procRef = process;
            Thread reader = new Thread(() -> readBounded(procRef.getInputStream(), buffer, safeMax), "ops-cmd-reader");
            reader.setDaemon(true);
            reader.start();

            boolean finished = process.waitFor(safeTimeout, TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                reader.join(500);
                return new CommandOutput(-1, true, StackTraceParserRegistry.decodeBytesSafely(buffer.toByteArray()),
                        "命令执行超时 (" + safeTimeout + "ms)");
            }
            reader.join(1000);
            String text = StackTraceParserRegistry.decodeBytesSafely(buffer.toByteArray());
            return new CommandOutput(process.exitValue(), false, text, null);
        } catch (IOException ex) {
            return new CommandOutput(-1, false, "", "无法启动命令: " + ex.getMessage());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.destroyForcibly();
            }
            return new CommandOutput(-1, true, "", "命令执行被中断");
        }
    }

    private static void readBounded(InputStream in, ByteArrayOutputStream out, int maxBytes) {
        byte[] chunk = new byte[4096];
        int total = 0;
        try {
            int n;
            while ((n = in.read(chunk)) != -1) {
                if (total < maxBytes) {
                    int toWrite = Math.min(n, maxBytes - total);
                    out.write(chunk, 0, toWrite);
                    total += toWrite;
                }
            }
        } catch (IOException ignored) {
        }
    }
}
