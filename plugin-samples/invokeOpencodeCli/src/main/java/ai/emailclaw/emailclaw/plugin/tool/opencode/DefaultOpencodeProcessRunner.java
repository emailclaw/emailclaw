/*
 * The MIT License (MIT)
 * Copyright © 2026 the original author or authors
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the “Software”), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED “AS IS”, WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package ai.emailclaw.emailclaw.plugin.tool.opencode;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Industrial-grade default implementation of {@link OpencodeProcessRunner}.
 *
 * <p>Spawns the OpenCode CLI binary via {@link ProcessBuilder} with {@code run} command ({@code
 * opencode run [message..]}), enabling {@code --format json} streaming NDJSON heartbeats,
 * immediate {@code sessionID} discovery, dual-layer timeout enforcement (idle timeout vs. hard
 * ceiling), and graceful {@code SIGTERM} -> {@code SIGKILL} process-tree termination.
 */
public class DefaultOpencodeProcessRunner implements OpencodeProcessRunner {

    public static final int DEFAULT_IDLE_TIMEOUT_SECONDS = 180;
    public static final int DEFAULT_GRACEFUL_SHUTDOWN_SECONDS = 5;
    private static final int MAX_CAPTURED_BUFFER_CHARS = 512 * 1024;
    private static final long WATCHDOG_POLL_MILLIS = 200L;

    private static final Logger LOGGER =
            Logger.getLogger(DefaultOpencodeProcessRunner.class.getName());

    private final OpencodePathResolver pathResolver;
    private final int gracefulShutdownSeconds;

    /** Constructs a runner with default path resolution and 5-second graceful shutdown window. */
    public DefaultOpencodeProcessRunner() {
        this(new DefaultOpencodePathResolver(), DEFAULT_GRACEFUL_SHUTDOWN_SECONDS);
    }

    /**
     * Dependency-injected constructor with custom path resolver adhering to Pure DI.
     *
     * @param pathResolver Strategy for resolving the OpenCode CLI binary path
     */
    public DefaultOpencodeProcessRunner(OpencodePathResolver pathResolver) {
        this(pathResolver, DEFAULT_GRACEFUL_SHUTDOWN_SECONDS);
    }

    /**
     * Full Pure DI constructor allowing test override of the graceful shutdown grace period.
     *
     * @param pathResolver Strategy for resolving the OpenCode CLI binary path
     * @param gracefulShutdownSeconds Seconds to wait after {@code SIGTERM} before {@code SIGKILL}
     */
    public DefaultOpencodeProcessRunner(
            OpencodePathResolver pathResolver, int gracefulShutdownSeconds) {
        this.pathResolver = pathResolver != null ? pathResolver : new DefaultOpencodePathResolver();
        this.gracefulShutdownSeconds = Math.max(1, gracefulShutdownSeconds);
    }

    /**
     * Backward-compatible overload building command arguments for {@code opencode run}.
     *
     * @param cliPath Executable path or binary name
     * @param prompt Prompt message
     * @param model Optional model override
     * @param extraArgs Optional extra CLI flags
     * @param continueLastSession Whether to append {@code --continue}
     * @return Immutable argument list
     */
    List<String> buildCommand(
            String cliPath,
            String prompt,
            String model,
            String extraArgs,
            boolean continueLastSession) {
        return buildCommand(cliPath, prompt, model, null, extraArgs, continueLastSession, null);
    }

    /**
     * Builds the command arguments for {@code opencode run}.
     *
     * <p>Enforces session isolation and streaming output:
     *
     * <ul>
     *   <li>When {@code conversation} is provided, passes {@code --session <id>} and strips
     *       conflicting {@code -c}/{@code --continue} flags.
     *   <li>When {@code conversation} is blank and {@code continueLastSession} is true, passes
     *       {@code --continue}. Otherwise launches a clean isolated session.
     *   <li>Appends {@code --format json} and {@code --auto} unless explicitly specified in {@code
     *       extraArgs}.
     * </ul>
     *
     * @param cliPath Executable path or binary name
     * @param prompt Prompt message
     * @param model Optional model override ({@code -m})
     * @param effort Optional reasoning effort variant ({@code --variant})
     * @param extraArgs Optional extra CLI flags
     * @param continueLastSession Whether to continue the last active session
     * @param conversation Explicit or auto-resumed OpenCode session ID
     * @return Command token list for {@link ProcessBuilder}
     */
    List<String> buildCommand(
            String cliPath,
            String prompt,
            String model,
            String effort,
            String extraArgs,
            boolean continueLastSession,
            String conversation) {
        List<String> command = new ArrayList<>();
        String effectiveCliPath =
                (cliPath != null && !cliPath.isBlank()) ? cliPath.trim() : "opencode";
        String resolvedCliPath = pathResolver.resolveCliPath(effectiveCliPath);
        command.add(resolvedCliPath);
        command.add("run");

        boolean hasExplicitConversation = conversation != null && !conversation.isBlank();
        boolean hasContinueInExtra = false;
        boolean hasSessionInExtra = false;
        boolean hasAuto = false;
        boolean hasFormat = false;
        boolean hasVariant = false;
        List<String> extraTokens = new ArrayList<>();

        if (extraArgs != null && !extraArgs.isBlank()) {
            String[] rawTokens = extraArgs.trim().split("\\s+");
            for (int i = 0; i < rawTokens.length; i++) {
                String token = rawTokens[i];
                if (token.isBlank()) {
                    continue;
                }
                if ("--continue".equals(token) || "-c".equals(token)) {
                    if (hasExplicitConversation) {
                        // Avoid conflicting -c and --session when an explicit session ID wins.
                        continue;
                    }
                    hasContinueInExtra = true;
                } else if ("--session".equals(token) || "-s".equals(token)) {
                    if (hasExplicitConversation) {
                        if (i + 1 < rawTokens.length) {
                            i++;
                        }
                        continue;
                    }
                    hasSessionInExtra = true;
                } else if (token.startsWith("--session=") || token.startsWith("-s=")) {
                    if (hasExplicitConversation) {
                        continue;
                    }
                    hasSessionInExtra = true;
                } else if ("--auto".equals(token)) {
                    hasAuto = true;
                } else if ("--format".equals(token)
                        || "-f".equals(token)
                        || token.startsWith("--format=")
                        || token.startsWith("-f=")) {
                    hasFormat = true;
                } else if ("--variant".equals(token) || token.startsWith("--variant=")) {
                    hasVariant = true;
                }
                extraTokens.add(token);
            }
        }

        if (hasExplicitConversation) {
            command.add("--session");
            command.add(conversation.trim());
        } else if (!hasSessionInExtra && continueLastSession && !hasContinueInExtra) {
            command.add("--continue");
        }

        if (model != null && !model.isBlank()) {
            command.add("-m");
            command.add(model.trim());
        }

        if (effort != null && !effort.isBlank() && !hasVariant) {
            command.add("--variant");
            command.add(effort.trim());
        }

        if (!hasFormat) {
            command.add("--format");
            command.add("json");
        }

        if (!hasAuto) {
            command.add("--auto");
        }

        command.addAll(extraTokens);

        if (prompt != null && !prompt.isBlank()) {
            command.add(prompt);
        }
        return command;
    }

    @Override
    public OpencodeExecutionResult execute(OpencodeExecutionRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("OpencodeExecutionRequest must not be null");
        }

        int effectiveHardTimeout = Math.max(1, request.hardTimeoutSeconds());
        int effectiveIdleTimeout =
                request.idleTimeoutSeconds() > 0
                        ? request.idleTimeoutSeconds()
                        : DEFAULT_IDLE_TIMEOUT_SECONDS;

        List<String> command =
                buildCommand(
                        request.cliPath(),
                        request.prompt(),
                        request.model(),
                        request.effort(),
                        request.extraArgs(),
                        request.continueLastSession(),
                        request.conversation());
        boolean usesJsonFormat = usesJsonFormat(command);

        ProcessBuilder processBuilder = new ProcessBuilder(command);
        if (request.workingDirectory() != null) {
            File dirFile = request.workingDirectory().toFile();
            if (dirFile.exists() && dirFile.isDirectory()) {
                processBuilder.directory(dirFile);
            }
        }

        // Redirect stdin from /dev/null so headless CLI tools never block waiting on terminal input
        File devNull = new File("/dev/null");
        if (devNull.exists()) {
            processBuilder.redirectInput(ProcessBuilder.Redirect.from(devNull));
        }

        processBuilder.environment().put("TERM", "dumb");
        processBuilder.environment().remove("CI");
        processBuilder.environment().put("NO_COLOR", "1");
        enrichSubprocessPath(processBuilder, command.get(0));

        LOGGER.log(
                Level.INFO,
                "Launching OpenCode CLI process: command={0}, workingDir={1}, hardTimeout={2}s,"
                        + " idleTimeout={3}s",
                new Object[] {
                    command, request.workingDirectory(), effectiveHardTimeout, effectiveIdleTimeout
                });

        Process process;
        try {
            process = processBuilder.start();
            try {
                // Ensure stdin pipe is immediately closed so subprocess receives EOF on stdin
                process.getOutputStream().close();
            } catch (IOException ignored) {
            }
        } catch (IOException e) {
            LOGGER.log(Level.SEVERE, "Failed to launch OpenCode CLI process: " + command.get(0), e);
            String diagnostic = buildLaunchFailureDiagnostic(command.get(0), e);
            return new OpencodeExecutionResult(
                    -1,
                    "",
                    diagnostic,
                    false,
                    false,
                    diagnostic,
                    OpencodeTimeoutReason.NONE,
                    null,
                    null,
                    null);
        }

        OpencodeStreamEventParser streamParser =
                new OpencodeStreamEventParser(request.onConversationIdDiscovered());
        StringBuilder stdoutBuilder = new StringBuilder();
        StringBuilder stderrBuilder = new StringBuilder();
        long startNanos = System.nanoTime();
        AtomicLong lastActivityNanos = new AtomicLong(startNanos);

        CompletableFuture<Void> stdoutFuture =
                CompletableFuture.runAsync(
                        () -> {
                            try (BufferedReader reader =
                                    new BufferedReader(
                                            new InputStreamReader(
                                                    process.getInputStream(),
                                                    StandardCharsets.UTF_8))) {
                                String line;
                                while ((line = reader.readLine()) != null) {
                                    appendBounded(stdoutBuilder, line);
                                    boolean active =
                                            usesJsonFormat
                                                    ? streamParser.acceptLine(line)
                                                    : !line.isBlank();
                                    if (active) {
                                        lastActivityNanos.set(System.nanoTime());
                                    }
                                }
                            } catch (IOException e) {
                                LOGGER.log(
                                        Level.FINE,
                                        "Error reading stdout from OpenCode CLI process",
                                        e);
                            }
                        });

        CompletableFuture<Void> stderrFuture =
                CompletableFuture.runAsync(
                        () -> {
                            try (BufferedReader reader =
                                    new BufferedReader(
                                            new InputStreamReader(
                                                    process.getErrorStream(),
                                                    StandardCharsets.UTF_8))) {
                                String line;
                                while ((line = reader.readLine()) != null) {
                                    appendBounded(stderrBuilder, line);
                                    if (!line.isBlank()) {
                                        lastActivityNanos.set(System.nanoTime());
                                    }
                                }
                            } catch (IOException e) {
                                LOGGER.log(
                                        Level.FINE,
                                        "Error reading stderr from OpenCode CLI process",
                                        e);
                            }
                        });

        OpencodeTimeoutReason timeoutReason = OpencodeTimeoutReason.NONE;
        long hardTimeoutMillis = TimeUnit.SECONDS.toMillis(effectiveHardTimeout);
        long idleTimeoutMillis = TimeUnit.SECONDS.toMillis(effectiveIdleTimeout);

        try {
            while (process.isAlive()) {
                long nowNanos = System.nanoTime();
                long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(nowNanos - startNanos);
                long idleMillis = TimeUnit.NANOSECONDS.toMillis(nowNanos - lastActivityNanos.get());

                if (elapsedMillis >= hardTimeoutMillis) {
                    timeoutReason = OpencodeTimeoutReason.HARD_TIMEOUT;
                    break;
                }
                if (idleMillis >= idleTimeoutMillis) {
                    timeoutReason = OpencodeTimeoutReason.IDLE_TIMEOUT;
                    break;
                }

                long remainingHardMillis = hardTimeoutMillis - elapsedMillis;
                long remainingIdleMillis = idleTimeoutMillis - idleMillis;
                long waitMillis =
                        Math.min(
                                WATCHDOG_POLL_MILLIS,
                                Math.max(1L, Math.min(remainingHardMillis, remainingIdleMillis)));
                if (process.waitFor(waitMillis, TimeUnit.MILLISECONDS)) {
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.log(Level.WARNING, "OpenCode CLI execution thread was interrupted", e);
            terminateProcessGracefully(process, gracefulShutdownSeconds);
            awaitStreamsQuietly(stdoutFuture, stderrFuture, 1);
            OpencodeStreamSummary summary = streamParser.snapshot();
            String stdout = snapshotBuffer(stdoutBuilder);
            String conversationId = resolveConversationId(summary, stdout, request.conversation());
            return new OpencodeExecutionResult(
                    -1,
                    stdout,
                    snapshotBuffer(stderrBuilder),
                    false,
                    false,
                    "OpenCode CLI execution was interrupted.",
                    OpencodeTimeoutReason.NONE,
                    conversationId,
                    summary.lastStageSummary(),
                    summary);
        }

        if (timeoutReason != OpencodeTimeoutReason.NONE) {
            OpencodeStreamSummary preTerminateSummary = streamParser.snapshot();
            LOGGER.log(
                    Level.WARNING,
                    "OpenCode CLI execution triggered {0} (hard={1}s, idle={2}s, sessionId={3},"
                            + " stage={4}); sending SIGTERM then SIGKILL fallback",
                    new Object[] {
                        timeoutReason,
                        effectiveHardTimeout,
                        effectiveIdleTimeout,
                        preTerminateSummary.conversationId(),
                        preTerminateSummary.lastStageSummary()
                    });
            terminateProcessGracefully(process, gracefulShutdownSeconds);
            awaitStreamsQuietly(stdoutFuture, stderrFuture, 2);

            OpencodeStreamSummary summary = streamParser.snapshot();
            String stdout = snapshotBuffer(stdoutBuilder);
            String stderr = snapshotBuffer(stderrBuilder);
            String conversationId = resolveConversationId(summary, stdout, request.conversation());
            String timeoutMessage =
                    timeoutReason == OpencodeTimeoutReason.IDLE_TIMEOUT
                            ? "OpenCode CLI execution exceeded idle timeout of "
                                    + effectiveIdleTimeout
                                    + " seconds without streaming activity."
                            : "OpenCode CLI execution exceeded hard timeout of "
                                    + effectiveHardTimeout
                                    + " seconds.";

            return new OpencodeExecutionResult(
                    -1,
                    stdout,
                    stderr,
                    true,
                    false,
                    timeoutMessage,
                    timeoutReason,
                    conversationId,
                    summary.lastStageSummary(),
                    summary);
        }

        awaitStreamsQuietly(stdoutFuture, stderrFuture, 5);

        int exitCode = process.exitValue();
        String stdout = snapshotBuffer(stdoutBuilder);
        String stderr = snapshotBuffer(stderrBuilder);
        OpencodeStreamSummary summary = streamParser.snapshot();
        String conversationId = resolveConversationId(summary, stdout, request.conversation());

        boolean hasStreamError =
                "error".equalsIgnoreCase(summary.terminalStatus())
                        && summary.terminalError() != null
                        && !summary.terminalError().isBlank();
        boolean success = (exitCode == 0) && !hasStreamError;

        String errorMsg = null;
        if (!success) {
            if (hasStreamError) {
                errorMsg = summary.terminalError();
            } else if (!stderr.isBlank()) {
                errorMsg = stderr;
            } else {
                errorMsg = "OpenCode CLI exited with non-zero code " + exitCode;
            }
        }

        LOGGER.log(
                Level.INFO,
                "OpenCode CLI process completed: exitCode={0}, success={1}, sessionId={2},"
                        + " events={3}, stdoutLength={4}, stderrLength={5}",
                new Object[] {
                    exitCode,
                    success,
                    conversationId,
                    summary.totalEvents(),
                    stdout.length(),
                    stderr.length()
                });

        return new OpencodeExecutionResult(
                exitCode,
                stdout,
                stderr,
                false,
                success,
                errorMsg,
                OpencodeTimeoutReason.NONE,
                conversationId,
                summary.lastStageSummary(),
                summary);
    }

    private boolean usesJsonFormat(List<String> command) {
        for (int i = 0; i < command.size(); i++) {
            String token = command.get(i);
            if ("--format".equals(token) || "-f".equals(token)) {
                if (i + 1 < command.size()) {
                    return "json".equalsIgnoreCase(command.get(i + 1));
                }
            } else if (token.startsWith("--format=")) {
                return "json".equalsIgnoreCase(token.substring("--format=".length()));
            } else if (token.startsWith("-f=")) {
                return "json".equalsIgnoreCase(token.substring("-f=".length()));
            }
        }
        return false;
    }

    private void appendBounded(StringBuilder builder, String line) {
        synchronized (builder) {
            if (builder.length() < MAX_CAPTURED_BUFFER_CHARS) {
                builder.append(line).append(System.lineSeparator());
            }
        }
    }

    private String snapshotBuffer(StringBuilder builder) {
        synchronized (builder) {
            return builder.toString().trim();
        }
    }

    private String resolveConversationId(
            OpencodeStreamSummary summary, String stdout, String requestConversation) {
        if (summary != null
                && summary.conversationId() != null
                && !summary.conversationId().isBlank()) {
            return summary.conversationId();
        }
        String parsed = OpencodeJsonUtils.extractConversationId(stdout);
        if (parsed != null && !parsed.isBlank()) {
            return parsed;
        }
        return (requestConversation != null && !requestConversation.isBlank())
                ? requestConversation.trim()
                : null;
    }

    private void terminateProcessGracefully(Process process, int graceSeconds) {
        try {
            process.descendants().forEach(ProcessHandle::destroy);
        } catch (Exception ignored) {
        }
        process.destroy();

        boolean exited = false;
        try {
            exited = process.waitFor(Math.max(1, graceSeconds), TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        if (!exited && process.isAlive()) {
            LOGGER.log(
                    Level.WARNING,
                    "OpenCode CLI process did not exit within {0}s SIGTERM grace period,"
                            + " escalating to SIGKILL",
                    graceSeconds);
            try {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
            } catch (Exception ignored) {
            }
            process.destroyForcibly();
            try {
                process.waitFor(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void awaitStreamsQuietly(
            CompletableFuture<Void> stdoutFuture,
            CompletableFuture<Void> stderrFuture,
            int waitSeconds) {
        try {
            CompletableFuture.allOf(stdoutFuture, stderrFuture).get(waitSeconds, TimeUnit.SECONDS);
        } catch (Exception e) {
            stdoutFuture.cancel(true);
            stderrFuture.cancel(true);
            LOGGER.log(Level.FINE, "Timeout or interruption while draining CLI streams", e);
        }
    }

    /**
     * Enriches the subprocess environment {@code PATH} with the binary's parent directory and {@code ~/.local/bin}.
     *
     * @param processBuilder The ProcessBuilder to enrich
     * @param executablePath The resolved binary path being executed
     */
    void enrichSubprocessPath(ProcessBuilder processBuilder, String executablePath) {
        String existingPath = processBuilder.environment().get("PATH");
        if (existingPath == null) {
            existingPath = System.getenv("PATH");
            if (existingPath == null) {
                existingPath = "";
            }
        }

        String userHome = System.getProperty("user.home");
        List<String> extraDirs = new ArrayList<>();

        if (executablePath != null
                && (executablePath.contains("/") || executablePath.contains("\\"))) {
            try {
                Path parent = Paths.get(executablePath).toAbsolutePath().getParent();
                if (parent != null && Files.isDirectory(parent)) {
                    extraDirs.add(parent.normalize().toString());
                }
            } catch (Exception ignored) {
            }
        }

        if (userHome != null && !userHome.isBlank()) {
            Path opencodeBin = Paths.get(userHome, ".opencode", "bin");
            if (Files.isDirectory(opencodeBin)) {
                extraDirs.add(opencodeBin.toAbsolutePath().normalize().toString());
            }
            Path localBin = Paths.get(userHome, ".local", "bin");
            if (Files.isDirectory(localBin)) {
                extraDirs.add(localBin.toAbsolutePath().normalize().toString());
            }
        }

        if (!extraDirs.isEmpty()) {
            String pathSeparator = File.pathSeparator;
            StringBuilder newPath = new StringBuilder();
            for (String extraDir : extraDirs) {
                if (!existingPath.contains(extraDir)) {
                    newPath.append(extraDir).append(pathSeparator);
                }
            }
            newPath.append(existingPath);
            processBuilder.environment().put("PATH", newPath.toString());
            LOGGER.log(Level.FINE, "Enriched subprocess PATH: {0}", newPath);
        }
    }

    /**
     * Generates a clear, actionable diagnostic message when process spawning fails with {@link IOException}.
     *
     * @param binaryPath Binary path that failed to launch
     * @param ex Caught IOException
     * @return Formatted diagnostic guidance
     */
    private String buildLaunchFailureDiagnostic(String binaryPath, IOException ex) {
        String errorMsg = ex.getMessage() != null ? ex.getMessage() : "";
        if (errorMsg.contains("error=2") || errorMsg.contains("No such file")) {
            return "Failed to start OpenCode CLI process ('"
                    + binaryPath
                    + "'): Executable not found. Please ensure OpenCode CLI is installed (e.g. via"
                    + " 'curl -fsSL https://opencode.ai/install.sh | bash' or 'npm i -g"
                    + " opencode-ai'), ensure $HOME/.opencode/bin or $HOME/.local/bin is in your"
                    + " PATH, or configure the 'cli_path' setting.";
        }
        return "Failed to start OpenCode CLI process ('" + binaryPath + "'): " + errorMsg;
    }
}
