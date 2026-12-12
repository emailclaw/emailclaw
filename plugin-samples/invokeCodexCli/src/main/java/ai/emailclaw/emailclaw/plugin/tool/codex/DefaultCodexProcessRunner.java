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
package ai.emailclaw.emailclaw.plugin.tool.codex;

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
 * Industrial-grade default implementation of {@link CodexProcessRunner}.
 *
 * <p>Spawns the Codex CLI binary via {@link ProcessBuilder} with {@code exec --json}, concurrently
 * capturing standard output and error streams in non-blocking threads, parsing JSONL events
 * incrementally for activity heartbeats and immediate {@code thread_id} capture, enforcing
 * dual-layer timeouts (idle inactivity + hard wall-clock limit), and performing graceful
 * SIGTERM-then-SIGKILL process termination.
 */
public class DefaultCodexProcessRunner implements CodexProcessRunner {

    private static final Logger LOGGER =
            Logger.getLogger(DefaultCodexProcessRunner.class.getName());

    public static final int DEFAULT_IDLE_TIMEOUT_SECONDS = 180;
    public static final int DEFAULT_GRACEFUL_SHUTDOWN_SECONDS = 5;
    private static final int MAX_CAPTURED_STDOUT_CHARS = 2 * 1024 * 1024;
    private static final int MAX_CAPTURED_STDERR_CHARS = 512 * 1024;
    private static final long WATCHDOG_SLICE_MILLIS = 250L;

    private final CodexPathResolver pathResolver;
    private final int gracefulShutdownSeconds;

    public DefaultCodexProcessRunner() {
        this(new DefaultCodexPathResolver(), DEFAULT_GRACEFUL_SHUTDOWN_SECONDS);
    }

    public DefaultCodexProcessRunner(CodexPathResolver pathResolver) {
        this(pathResolver, DEFAULT_GRACEFUL_SHUTDOWN_SECONDS);
    }

    /**
     * Pure DI constructor configuring path resolution and graceful SIGTERM wait window.
     *
     * @param pathResolver Strategy for resolving the {@code codex} binary
     * @param gracefulShutdownSeconds Seconds to wait after {@code process.destroy()} (SIGTERM)
     *     before escalating to {@code process.destroyForcibly()} (SIGKILL)
     */
    public DefaultCodexProcessRunner(CodexPathResolver pathResolver, int gracefulShutdownSeconds) {
        this.pathResolver = pathResolver != null ? pathResolver : new DefaultCodexPathResolver();
        this.gracefulShutdownSeconds =
                gracefulShutdownSeconds > 0
                        ? gracefulShutdownSeconds
                        : DEFAULT_GRACEFUL_SHUTDOWN_SECONDS;
    }

    /**
     * Builds the command arguments for {@code codex exec}.
     *
     * <p>Session flag precedence:
     * <ol>
     *   <li>If {@code conversation} is non-blank, generates {@code codex exec resume [OPTIONS]
     *       <SESSION_ID> [PROMPT]} without {@code --last}.</li>
     *   <li>Otherwise, if {@code continueLastSession} is true (and {@code resume} is not already
     *       present in {@code extraArgs}), generates {@code codex exec resume --last [OPTIONS]
     *       [PROMPT]}.</li>
     *   <li>Otherwise, generates {@code codex exec [OPTIONS] [PROMPT]} for a new session.</li>
     * </ol>
     *
     * <p>Automatically appends {@code --json} unless already specified in {@code extraArgs} so
     * Codex emits structured JSONL events containing {@code thread_id}. Omits {@code -s}/{@code
     * --sandbox} whenever resuming, as {@code codex exec resume} rejects sandbox flags.
     */
    List<String> buildCommand(
            String cliPath,
            String prompt,
            String model,
            String effort,
            String sandbox,
            String extraArgs,
            boolean continueLastSession,
            String conversation) {
        List<String> command = new ArrayList<>();
        String effectiveCliPath =
                (cliPath != null && !cliPath.isBlank()) ? cliPath.trim() : "codex";
        String resolvedCliPath = pathResolver.resolveCliPath(effectiveCliPath);
        command.add(resolvedCliPath);
        command.add("exec");

        String normalizedConversation =
                (conversation != null && !conversation.isBlank()) ? conversation.trim() : null;

        boolean hasResume = false;
        boolean hasLast = false;
        boolean hasSkipGitCheck = false;
        boolean hasSandbox = false;
        boolean hasModel = false;
        boolean hasEffort = false;
        boolean hasJson = false;
        List<String> extraTokens = new ArrayList<>();

        if (extraArgs != null && !extraArgs.isBlank()) {
            for (String token : extraArgs.trim().split("\\s+")) {
                if (!token.isBlank()) {
                    if ("resume".equals(token)) {
                        hasResume = true;
                    }
                    if ("--last".equals(token)) {
                        hasLast = true;
                    }
                    if ("--skip-git-repo-check".equals(token)) {
                        hasSkipGitCheck = true;
                    }
                    if ("-s".equals(token)
                            || "--sandbox".equals(token)
                            || token.startsWith("--sandbox=")) {
                        hasSandbox = true;
                    }
                    if ("-m".equals(token)
                            || "--model".equals(token)
                            || token.startsWith("--model=")) {
                        hasModel = true;
                    }
                    if (token.startsWith("model_reasoning_effort=")
                            || token.contains("model_reasoning_effort=")) {
                        hasEffort = true;
                    }
                    if ("--json".equals(token)) {
                        hasJson = true;
                    }
                    extraTokens.add(token);
                }
            }
        }

        if (normalizedConversation != null && hasLast) {
            LOGGER.warning(
                    "Both explicit conversation ID and --last were supplied; prioritizing"
                            + " conversation ID and stripping conflicting --last from extra_args");
            extraTokens.removeIf("--last"::equals);
            hasLast = false;
        }

        boolean isResume = normalizedConversation != null || hasResume || continueLastSession;

        if (normalizedConversation != null) {
            if (!hasResume) {
                command.add("resume");
            }
        } else if (continueLastSession && !hasResume) {
            command.add("resume");
            if (!hasLast) {
                command.add("--last");
            }
        }

        if (!hasSkipGitCheck) {
            command.add("--skip-git-repo-check");
        }

        if (!hasJson) {
            command.add("--json");
        }

        if (model != null && !model.isBlank() && !hasModel) {
            command.add("-m");
            command.add(model.trim());
        }

        if (effort != null && !effort.isBlank() && !hasEffort) {
            command.add("-c");
            command.add("model_reasoning_effort=\"" + effort.trim() + "\"");
        }

        // -s / --sandbox is only valid for new executions (codex exec), not for 'codex exec resume'
        if (!isResume && sandbox != null && !sandbox.isBlank() && !hasSandbox) {
            command.add("-s");
            command.add(sandbox.trim());
        }

        command.addAll(extraTokens);

        if (normalizedConversation != null) {
            command.add(normalizedConversation);
        }

        if (prompt != null && !prompt.isBlank()) {
            command.add(prompt);
        }
        return command;
    }

    /**
     * Backward-compatible overload of {@link #buildCommand} without explicit effort or
     * conversation ID.
     */
    List<String> buildCommand(
            String cliPath,
            String prompt,
            String model,
            String sandbox,
            String extraArgs,
            boolean continueLastSession) {
        return buildCommand(
                cliPath, prompt, model, null, sandbox, extraArgs, continueLastSession, null);
    }

    @Override
    public CodexExecutionResult execute(CodexExecutionRequest request) {
        if (request == null) {
            return new CodexExecutionResult(
                    -1,
                    "",
                    "Execution request cannot be null.",
                    false,
                    false,
                    "Execution request cannot be null.",
                    CodexTimeoutReason.NONE,
                    null,
                    null,
                    null);
        }

        int effectiveHardTimeoutSeconds =
                request.hardTimeoutSeconds() > 0
                        ? request.hardTimeoutSeconds()
                        : InvokeCodexCliTool.DEFAULT_TIMEOUT_SECONDS;
        int requestedIdleSeconds =
                request.idleTimeoutSeconds() > 0
                        ? request.idleTimeoutSeconds()
                        : DEFAULT_IDLE_TIMEOUT_SECONDS;
        int effectiveIdleTimeoutSeconds =
                Math.min(requestedIdleSeconds, effectiveHardTimeoutSeconds);

        List<String> command =
                buildCommand(
                        request.cliPath(),
                        request.prompt(),
                        request.model(),
                        request.effort(),
                        request.sandbox(),
                        request.extraArgs(),
                        request.continueLastSession(),
                        request.conversation());

        ProcessBuilder processBuilder = new ProcessBuilder(command);
        Path workingDirectory = request.workingDirectory();
        if (workingDirectory != null) {
            File dirFile = workingDirectory.toFile();
            if (dirFile.exists() && dirFile.isDirectory()) {
                processBuilder.directory(dirFile);
            }
        }

        // Industrial-grade non-blocking environment:
        // Redirect stdin from /dev/null so headless CLI tools never block waiting on stdin/input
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
                "Launching Codex CLI process: command={0}, workingDir={1}, hardTimeout={2}s,"
                        + " idleTimeout={3}s, model={4}, effort={5}, continueLastSession={6},"
                        + " conversation={7}",
                new Object[] {
                    command,
                    workingDirectory,
                    effectiveHardTimeoutSeconds,
                    effectiveIdleTimeoutSeconds,
                    request.model(),
                    request.effort(),
                    request.continueLastSession(),
                    request.conversation()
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
            LOGGER.log(Level.SEVERE, "Failed to launch Codex CLI process: " + command.get(0), e);
            String diagnostic = buildLaunchFailureDiagnostic(command.get(0), e);
            return new CodexExecutionResult(
                    -1,
                    "",
                    diagnostic,
                    false,
                    false,
                    diagnostic,
                    CodexTimeoutReason.NONE,
                    request.conversation(),
                    null,
                    null);
        }

        StringBuilder stdoutBuilder = new StringBuilder();
        StringBuilder stderrBuilder = new StringBuilder();
        CodexStreamEventParser streamParser =
                new CodexStreamEventParser(request.onConversationIdDiscovered());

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
                                    appendBounded(stdoutBuilder, line, MAX_CAPTURED_STDOUT_CHARS);
                                    if (streamParser.acceptLine(line)) {
                                        lastActivityNanos.set(System.nanoTime());
                                    }
                                }
                            } catch (IOException e) {
                                LOGGER.log(
                                        Level.FINE,
                                        "Error reading stdout from Codex CLI process",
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
                                    appendBounded(stderrBuilder, line, MAX_CAPTURED_STDERR_CHARS);
                                }
                            } catch (IOException e) {
                                LOGGER.log(
                                        Level.FINE,
                                        "Error reading stderr from Codex CLI process",
                                        e);
                            }
                        });

        long hardTimeoutNanos = TimeUnit.SECONDS.toNanos(effectiveHardTimeoutSeconds);
        long idleTimeoutNanos = TimeUnit.SECONDS.toNanos(effectiveIdleTimeoutSeconds);
        long hardDeadlineNanos = startNanos + hardTimeoutNanos;
        long sliceNanos = TimeUnit.MILLISECONDS.toNanos(WATCHDOG_SLICE_MILLIS);

        CodexTimeoutReason timeoutReason = CodexTimeoutReason.NONE;
        try {
            while (true) {
                long now = System.nanoTime();
                long hardRemaining = hardDeadlineNanos - now;
                if (hardRemaining <= 0) {
                    timeoutReason = CodexTimeoutReason.HARD_TIMEOUT;
                    break;
                }
                long idleElapsed = now - lastActivityNanos.get();
                long idleRemaining = idleTimeoutNanos - idleElapsed;
                if (idleRemaining <= 0) {
                    timeoutReason = CodexTimeoutReason.IDLE_TIMEOUT;
                    break;
                }
                long waitNanos = Math.min(sliceNanos, Math.min(hardRemaining, idleRemaining));
                if (process.waitFor(Math.max(1L, waitNanos), TimeUnit.NANOSECONDS)) {
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.log(Level.WARNING, "Codex CLI execution thread was interrupted", e);
            destroyForciblyWithDescendants(process);
            awaitStreamsQuietly(stdoutFuture, stderrFuture, 1);
            CodexStreamSummary summary = streamParser.snapshot();
            String conversationId =
                    summary.conversationId() != null
                            ? summary.conversationId()
                            : request.conversation();
            return new CodexExecutionResult(
                    -1,
                    snapshotBuffer(stdoutBuilder),
                    snapshotBuffer(stderrBuilder),
                    false,
                    false,
                    "Codex CLI execution was interrupted.",
                    CodexTimeoutReason.NONE,
                    conversationId,
                    summary.lastStageSummary(),
                    summary);
        }

        if (timeoutReason != CodexTimeoutReason.NONE) {
            long elapsedSeconds =
                    Math.max(1L, TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startNanos));
            long idleSeconds =
                    Math.max(
                            1L,
                            TimeUnit.NANOSECONDS.toSeconds(
                                    System.nanoTime() - lastActivityNanos.get()));
            CodexStreamSummary preKillSummary = streamParser.snapshot();
            LOGGER.log(
                    Level.WARNING,
                    "Codex CLI execution timed out: reason={0}, elapsed={1}s, idle={2}s,"
                            + " hardLimit={3}s, idleLimit={4}s, conversationId={5},"
                            + " lastStage={6}; initiating graceful SIGTERM ({7}s grace)",
                    new Object[] {
                        timeoutReason,
                        elapsedSeconds,
                        idleSeconds,
                        effectiveHardTimeoutSeconds,
                        effectiveIdleTimeoutSeconds,
                        preKillSummary.conversationId(),
                        preKillSummary.lastStageSummary(),
                        gracefulShutdownSeconds
                    });

            terminateGracefully(process, gracefulShutdownSeconds);
            awaitStreamsQuietly(stdoutFuture, stderrFuture, 2);

            CodexStreamSummary summary = streamParser.snapshot();
            String capturedConversationId =
                    summary.conversationId() != null
                            ? summary.conversationId()
                            : request.conversation();
            String timeoutMsg =
                    buildTimeoutMessage(
                            timeoutReason,
                            effectiveHardTimeoutSeconds,
                            effectiveIdleTimeoutSeconds,
                            elapsedSeconds,
                            idleSeconds,
                            capturedConversationId,
                            summary.lastStageSummary());

            return new CodexExecutionResult(
                    -1,
                    snapshotBuffer(stdoutBuilder),
                    snapshotBuffer(stderrBuilder),
                    true,
                    false,
                    timeoutMsg,
                    timeoutReason,
                    capturedConversationId,
                    summary.lastStageSummary(),
                    summary);
        }

        awaitStreamsQuietly(stdoutFuture, stderrFuture, 5);
        CodexStreamSummary summary = streamParser.snapshot();

        int exitCode = process.exitValue();
        String stdout = snapshotBuffer(stdoutBuilder).trim();
        String stderr = snapshotBuffer(stderrBuilder).trim();
        boolean streamReportedFailure = "ERROR".equalsIgnoreCase(summary.terminalStatus());
        boolean success = (exitCode == 0) && !streamReportedFailure;

        String errorMsg = null;
        if (!success) {
            if (summary.terminalError() != null && !summary.terminalError().isBlank()) {
                errorMsg = summary.terminalError();
            } else if (!stderr.isBlank()) {
                errorMsg = stderr;
            } else if (streamReportedFailure) {
                errorMsg = "Codex CLI reported turn failure (exitCode=" + exitCode + ")";
            } else {
                errorMsg = "Codex CLI exited with non-zero code " + exitCode;
            }
        }

        String capturedConversationId =
                summary.conversationId() != null
                        ? summary.conversationId()
                        : request.conversation();

        LOGGER.log(
                Level.INFO,
                "Codex CLI process completed: exitCode={0}, success={1}, conversationId={2},"
                        + " totalEvents={3}, toolCalls={4}, stdoutLength={5}, stderrLength={6}",
                new Object[] {
                    exitCode,
                    success,
                    capturedConversationId,
                    summary.totalEvents(),
                    summary.toolCallCount(),
                    stdout.length(),
                    stderr.length()
                });

        return new CodexExecutionResult(
                exitCode,
                stdout,
                stderr,
                false,
                success,
                errorMsg,
                CodexTimeoutReason.NONE,
                capturedConversationId,
                summary.lastStageSummary(),
                summary);
    }

    /**
     * Terminates the process gracefully by sending SIGTERM ({@link Process#destroy()}) and waiting
     * up to {@code graceSeconds} before escalating to {@link Process#destroyForcibly()} (SIGKILL)
     * across the process tree.
     */
    private void terminateGracefully(Process process, int graceSeconds) {
        if (process == null || !process.isAlive()) {
            return;
        }
        try {
            process.destroy();
            boolean exited = process.waitFor(Math.max(1, graceSeconds), TimeUnit.SECONDS);
            if (!exited && process.isAlive()) {
                LOGGER.log(
                        Level.WARNING,
                        "Codex CLI process did not exit within {0}s after SIGTERM; escalating to"
                                + " destroyForcibly (SIGKILL)",
                        graceSeconds);
                destroyForciblyWithDescendants(process);
            } else {
                destroyStrayDescendants(process);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            destroyForciblyWithDescendants(process);
        } catch (Exception e) {
            LOGGER.log(Level.FINE, "Error during graceful termination of Codex CLI", e);
            destroyForciblyWithDescendants(process);
        }
    }

    private static void destroyForciblyWithDescendants(Process process) {
        if (process == null) {
            return;
        }
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception ignored) {
        }
        try {
            process.destroyForcibly();
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
        }
    }

    private static void destroyStrayDescendants(Process process) {
        try {
            process.descendants()
                    .filter(ProcessHandle::isAlive)
                    .forEach(ProcessHandle::destroyForcibly);
        } catch (Exception ignored) {
        }
    }

    private static void awaitStreamsQuietly(
            CompletableFuture<Void> stdoutFuture,
            CompletableFuture<Void> stderrFuture,
            int waitSeconds) {
        try {
            CompletableFuture.allOf(stdoutFuture, stderrFuture)
                    .get(Math.max(1, waitSeconds), TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOGGER.log(Level.FINE, "Timeout or error awaiting stream completion", e);
        } finally {
            stdoutFuture.cancel(true);
            stderrFuture.cancel(true);
        }
    }

    private static void appendBounded(StringBuilder target, String line, int maxChars) {
        synchronized (target) {
            int addition = line.length() + System.lineSeparator().length();
            if (addition >= maxChars) {
                target.setLength(0);
                target.append(line, Math.max(0, line.length() - maxChars), line.length());
                return;
            }
            if (target.length() + addition > maxChars) {
                int overflow = target.length() + addition - maxChars;
                target.delete(0, overflow);
            }
            target.append(line).append(System.lineSeparator());
        }
    }

    private static String snapshotBuffer(StringBuilder buffer) {
        synchronized (buffer) {
            return buffer.toString();
        }
    }

    private static String buildTimeoutMessage(
            CodexTimeoutReason reason,
            int hardTimeoutSeconds,
            int idleTimeoutSeconds,
            long elapsedSeconds,
            long idleSeconds,
            String conversationId,
            String lastStageSummary) {
        StringBuilder msg = new StringBuilder();
        if (reason == CodexTimeoutReason.IDLE_TIMEOUT) {
            msg.append("Codex CLI idle timeout: no JSONL activity for ")
                    .append(idleSeconds)
                    .append("s (limit ")
                    .append(idleTimeoutSeconds)
                    .append("s, elapsed ")
                    .append(elapsedSeconds)
                    .append("s).");
        } else {
            msg.append("Codex CLI execution timed out after ")
                    .append(hardTimeoutSeconds)
                    .append(" seconds (wall-clock hard limit reached).");
        }
        if (lastStageSummary != null && !lastStageSummary.isBlank()) {
            msg.append(" Last stage: ").append(lastStageSummary).append('.');
        }
        if (conversationId != null && !conversationId.isBlank()) {
            msg.append(" Resume with conversation=\"").append(conversationId).append("\".");
        }
        return msg.toString();
    }

    /**
     * Enriches the subprocess environment {@code PATH} with essential directories such as
     * the parent directory of the resolved executable and {@code $HOME/.local/bin},
     * ensuring headless or daemon executions locate companion utilities.
     *
     * @param processBuilder ProcessBuilder instance being prepared
     * @param executablePath Path of the resolved executable binary
     */
    private void enrichSubprocessPath(ProcessBuilder processBuilder, String executablePath) {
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
            return "Failed to start Codex CLI process ('"
                    + binaryPath
                    + "'): Executable not found. Please ensure Codex CLI is installed (e.g. via"
                    + " 'curl -fsSL https://chatgpt.com/codex/install.sh | sh' or 'npm install -g"
                    + " @openai/codex'), ensure $HOME/.local/bin is in your PATH, or configure the"
                    + " 'cli_path' setting.";
        }
        return "Failed to start Codex CLI process ('" + binaryPath + "'): " + errorMsg;
    }
}
