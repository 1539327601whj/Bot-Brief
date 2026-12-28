package com.ai.daily.backtest;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * 零凭据独立 Python 子进程沙箱执行器。
 *
 * <h2>四道运行隔离措施</h2>
 * <ol>
 *   <li>Classpath 内置的 {@code backtest/*.py} 解包到临时独立目录，不接受外部篡改路径；</li>
 *   <li>{@link ProcessBuilder#environment()} 彻底清空——子进程内存中不携带
 *       {@code DB_PASSWORD}、{@code JWT_SECRET}、{@code DEEPSEEK_API_KEY} 等任何后端环境变量；</li>
 *   <li>传入 {@code python -I} 隔离模式，在 Python 侧配合 AST 白名单与受限 {@code __builtins__}；</li>
 *   <li>输出字节数封顶（16 MB）+ 硬超时（默认 15 秒）强制 {@code destroyForcibly()}。</li>
 * </ol>
 */
@Slf4j
@Component
public class PythonSandboxExecutor {

    private static final List<String> SANDBOX_FILES = List.of(
            "__init__.py",
            "sandbox_ast.py",
            "indicators.py",
            "engine.py",
            "templates.py",
            "sandbox_runner.py"
    );

    private static final int MAX_OUTPUT_BYTES = 16 * 1024 * 1024;
    /** 限制并发 Python 沙箱子进程数量，避免多并发叠加 JVM 击穿 1280m 容器内存。 */
    private static final int MAX_CONCURRENT_RUNS = 2;

    private final ObjectMapper objectMapper;
    private final String configuredPythonBin;
    private final int timeoutSeconds;
    private final Semaphore runSemaphore = new Semaphore(MAX_CONCURRENT_RUNS, true);

    private volatile Path unpackedRunner;
    private volatile Path sandboxWorkDir;
    private volatile String resolvedPythonBin;

    public PythonSandboxExecutor(
            ObjectMapper objectMapper,
            @Value("${backtest.python-bin:}") String configuredPythonBin,
            @Value("${backtest.timeout-seconds:15}") int timeoutSeconds) {
        this.objectMapper = objectMapper;
        this.configuredPythonBin = configuredPythonBin == null ? "" : configuredPythonBin.trim();
        this.timeoutSeconds = Math.max(3, Math.min(60, timeoutSeconds));
    }

    public record SandboxResponse(
            boolean ok,
            Map<String, Object> data,
            String errorType,
            String error,
            Integer line
    ) {}

    public SandboxResponse fetchTemplates() {
        return invoke("templates", null);
    }

    public SandboxResponse validate(String code) {
        return invoke("validate", Map.of("code", code == null ? "" : code));
    }

    public SandboxResponse runBacktest(Map<String, Object> payload) {
        return invoke("run", payload);
    }

    private SandboxResponse invoke(String mode, Map<String, Object> stdinPayload) {
        boolean limited = "run".equals(mode);
        if (limited) {
            try {
                if (!runSemaphore.tryAcquire(10, TimeUnit.SECONDS)) {
                    return new SandboxResponse(
                            false, null, "BUSY",
                            "当前回测引擎并发已满，请数秒后再试", null);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("等待回测并发槽位被中断", e);
            }
        }
        try {
            return invokeInternal(mode, stdinPayload);
        } finally {
            if (limited) {
                runSemaphore.release();
            }
        }
    }

    private SandboxResponse invokeInternal(String mode, Map<String, Object> stdinPayload) {
        Path runner = ensureUnpacked();
        String python = resolvePython();
        ProcessBuilder pb = new ProcessBuilder(
                python, "-I", runner.toAbsolutePath().toString(), "--mode", mode
        );
        pb.directory(sandboxWorkDir.toFile());

        // 核心安全隔离：彻底清空继承的敏感环境变量（DB 密码、JWT 密钥、DeepSeek API Key 等）
        Map<String, String> env = pb.environment();
        String sysRoot = System.getenv("SYSTEMROOT");
        String winDir = System.getenv("WINDIR");
        String sysPath = System.getenv("PATH");
        String tempDir = sandboxWorkDir.toAbsolutePath().toString();
        env.clear();
        env.put("PYTHONIOENCODING", "UTF-8");
        env.put("PYTHONUNBUFFERED", "1");
        env.put("PYTHONDONTWRITEBYTECODE", "1");
        env.put("OPENBLAS_NUM_THREADS", "1");
        env.put("OMP_NUM_THREADS", "1");
        env.put("MKL_NUM_THREADS", "1");
        env.put("NUMEXPR_NUM_THREADS", "1");
        env.put("TEMP", tempDir);
        env.put("TMP", tempDir);
        if (isWindows()) {
            if (sysRoot != null) env.put("SYSTEMROOT", sysRoot);
            if (winDir != null) env.put("WINDIR", winDir);
            if (sysPath != null) env.put("PATH", sysPath);
        } else {
            env.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        }

        byte[] inputBytes;
        try {
            inputBytes = stdinPayload == null
                    ? new byte[0]
                    : objectMapper.writeValueAsBytes(stdinPayload);
        } catch (IOException e) {
            throw new IllegalStateException("序列化回测请求载荷失败：" + e.getMessage(), e);
        }

        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            throw new IllegalStateException(
                    "无法启动 Python 回测沙箱（解释器=" + python + "），请确认运行环境已安装 Python 3.10+："
                            + e.getMessage(), e);
        }

        CompletableFuture<Void> stdinWriter = CompletableFuture.runAsync(() -> {
            try (OutputStream os = process.getOutputStream()) {
                if (inputBytes.length > 0) {
                    os.write(inputBytes);
                    os.flush();
                }
            } catch (IOException ignored) {
                // 子进程若提前退出（如 templates 模式不读 stdin）会关闭管道，属正常情况
            }
        });

        CompletableFuture<byte[]> stdoutReader = CompletableFuture.supplyAsync(
                () -> readBounded(process.getInputStream(), MAX_OUTPUT_BYTES));
        CompletableFuture<byte[]> stderrReader = CompletableFuture.supplyAsync(
                () -> readBounded(process.getErrorStream(), 64 * 1024));

        boolean finished;
        try {
            finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("回测执行被中断", e);
        }

        if (!finished) {
            process.destroyForcibly();
            return new SandboxResponse(
                    false,
                    null,
                    "TIMEOUT",
                    "策略执行超过 " + timeoutSeconds + " 秒安全超时上限，已被沙箱强制终止（请检查是否存在死循环或过大计算量）",
                    null
            );
        }

        stdinWriter.join();
        byte[] stdoutBytes = stdoutReader.join();
        byte[] stderrBytes = stderrReader.join();

        String stdout = new String(stdoutBytes, StandardCharsets.UTF_8).trim();
        String stderr = new String(stderrBytes, StandardCharsets.UTF_8).trim();

        if (stdout.isEmpty()) {
            String msg = stderr.isEmpty()
                    ? "沙箱进程异常退出（exit=" + process.exitValue() + "）"
                    : "沙箱运行失败：" + truncate(stderr, 400);
            return new SandboxResponse(false, null, "PROCESS_ERROR", msg, null);
        }

        try {
            Map<String, Object> parsed = objectMapper.readValue(
                    stdout, new TypeReference<Map<String, Object>>() {});
            boolean ok = Boolean.TRUE.equals(parsed.get("ok"));
            @SuppressWarnings("unchecked")
            Map<String, Object> data = (parsed.get("data") instanceof Map<?, ?> m)
                    ? (Map<String, Object>) m
                    : null;
            String errorType = parsed.get("errorType") == null ? null : String.valueOf(parsed.get("errorType"));
            String error = parsed.get("error") == null ? null : String.valueOf(parsed.get("error"));
            Integer line = (parsed.get("line") instanceof Number n) ? n.intValue() : null;
            return new SandboxResponse(ok, data, errorType, error, line);
        } catch (IOException e) {
            log.warn("解析沙箱 JSON 输出失败 stdoutSnippet={} stderr={}", truncate(stdout, 200), truncate(stderr, 200));
            return new SandboxResponse(false, null, "PARSE_ERROR",
                    "沙箱输出解析异常：" + truncate(stderr.isEmpty() ? stdout : stderr, 300), null);
        }
    }

    private synchronized Path ensureUnpacked() {
        if (unpackedRunner != null && Files.isRegularFile(unpackedRunner)) {
            return unpackedRunner;
        }
        try {
            Path root = Files.createTempDirectory("briefmind-bt-sandbox-");
            Path pkgDir = root.resolve("backtest");
            Path workDir = root.resolve("work");
            Files.createDirectories(pkgDir);
            Files.createDirectories(workDir);
            for (String fileName : SANDBOX_FILES) {
                ClassPathResource res = new ClassPathResource("backtest/" + fileName);
                try (InputStream in = res.getInputStream()) {
                    Path target = pkgDir.resolve(fileName);
                    Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                    target.toFile().setReadOnly();
                }
            }
            this.sandboxWorkDir = workDir;
            this.unpackedRunner = pkgDir.resolve("sandbox_runner.py");
            return this.unpackedRunner;
        } catch (IOException e) {
            throw new IllegalStateException("初始化 Python 回测沙箱目录失败：" + e.getMessage(), e);
        }
    }

    private synchronized String resolvePython() {
        if (resolvedPythonBin != null) {
            return resolvedPythonBin;
        }
        if (!configuredPythonBin.isEmpty()) {
            resolvedPythonBin = configuredPythonBin;
            return resolvedPythonBin;
        }
        List<String> candidates = isWindows()
                ? List.of("python", "python3")
                : List.of("python3", "python");
        for (String candidate : candidates) {
            try {
                Process p = new ProcessBuilder(candidate, "--version").start();
                if (p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0) {
                    resolvedPythonBin = candidate;
                    log.info("策略回测沙箱已绑定 Python 解释器: {}", candidate);
                    return resolvedPythonBin;
                }
            } catch (Exception ignored) {
                // 尝试下一个候选命令
            }
        }
        resolvedPythonBin = isWindows() ? "python" : "python3";
        return resolvedPythonBin;
    }

    private static byte[] readBounded(InputStream in, int maxBytes) {
        try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            while ((n = stream.read(buf)) != -1) {
                int remain = maxBytes - total;
                if (remain <= 0) {
                    break;
                }
                int toWrite = Math.min(n, remain);
                out.write(buf, 0, toWrite);
                total += toWrite;
            }
            return out.toByteArray();
        } catch (IOException e) {
            return new byte[0];
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static String truncate(String s, int maxLen) {
        if (s == null || s.length() <= maxLen) return s;
        return s.substring(0, maxLen) + "...";
    }
}
