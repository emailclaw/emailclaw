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
package ai.emailclaw.emailclaw.plugin.tool.antigravity;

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
 * Industrial-grade default implementation of {@link AntigravityProcessRunner}.
 *
 * <p>Spawns the Antigravity CLI binary via {@link ProcessBuilder} with {@code -p} (headless print
 * mode) and {@code --output-format stream-json}, concurrently capturing standard output and error
 * streams in non-blocking threads, parsing NDJSON events incrementally for activity heartbeats
 * and immediate {@code conversation_id} capture, enforcing dual-layer timeouts (idle inactivity +
 * hard wall-clock limit), and performing graceful SIGTERM-then-SIGKILL process termination.
 */
public class DefaultAntigravityProcessRunner implements AntigravityProcessRunner {

    private static final Logger LOGGER =
            Logger.getLogger(DefaultAntigravityProcessRunner.class.getName());

    public static final int DEFAULT_IDLE_TIMEOUT_SECONDS = 180;
    public static final int DEFAULT_GRACEFUL_SHUTDOWN_SECONDS = 5;
    private static final int MAX_CAPTURED_STDOUT_CHARS = 2 * 1024 * 1024;
    private static final int MAX_CAPTURED_STDERR_CHARS = 512 * 1024;
    private static final long WATCHDOG_SLICE_MILLIS = 250L;

    private final AntigravityPathResolver pathResolver;
    private final int gracefulShutdownSeconds;

    public DefaultAntigravityProcessRunner() {
        this(new DefaultAntigravityPathResolver(), DEFAULT_GRACEFUL_SHUTDOWN_SECONDS);
    }

    public DefaultAntigravityProcessRunner(AntigravityPathResolver pathResolver) {
        this(pathResolver, DEFAULT_GRACEFUL_SHUTDOWN_SECONDS);
    }

    /**
     * Pure DI constructor configuring path resolution and graceful SIGTERM wait window.
     *
     * @param pathResolver Strategy for resolving the {@code agy} binary
     * @param gracefulShutdownSeconds Seconds to wait after {@code process.destroy()} (SIGTERM)
     *     before escalating to {@code process.destroyForcibly()} (SIGKILL)
     */
    public DefaultAntigravityProcessRunner(
            AntigravityPathResolver pathResolver, int gracefulShutdownSeconds) {
        this.pathResolver =
                pathResolver != null ? pathResolver : new DefaultAntigravityPathResolver();
        this.gracefulShutdownSeconds =
                gracefulShutdownSeconds > 0
                        ? gracefulShutdownSeconds
                        : DEFAULT_GRACEFUL_SHUTDOWN_SECONDS;
    }

    /**
     * Builds the command arguments for agy in print mode.
     *
     * <p>Session flag precedence:
     * <ol>
     *   <li>If {@code conversation} is non-blank (or {@code --conversation} is present in
     *       {@code extraArgs}), resumes that specific session via {@code --conversation <id>}
     *       without passing {@code -c}/{@code --continue}.</li>
     *   <li>Otherwise, if {@code continueLastSession} is true, adds {@code -c} to continue
     *       the most recent conversation.</li>
     *   <li>Otherwise, omits {@code -c}, {@code --continue}, and {@code --conversation} to
     *       start a brand-new session.</li>
     * </ol>
     *
     * <p>Automatically appends {@code --output-format stream-json} unless {@code --output-format}
     * is already specified in {@code extraArgs}, so {@code agy} streams NDJSON events with live
     * activity heartbeats and immediate {@code conversation_id} visibility.
     *
     * @param cliPath Path or binary name of the agy CLI
     * @param prompt The prompt to execute in print mode
     * @param model Optional model for the current CLI session (--model)
     * @param effort Optional reasoning effort for the current CLI session (--effort:
     *     low|medium|high|xhigh|max)
     * @param dangerouslySkipPermissions Whether to skip permission prompting
     * @param extraArgs Additional command line arguments
     * @param continueLastSession Whether to continue the most recent conversation (-c / --continue)
     * @param conversation Optional previous conversation/session ID to resume via --conversation
     * @return List of command line arguments
     */
    List<String> buildCommand(
            String cliPath,
            String prompt,
            String model,
            String effort,
            boolean dangerouslySkipPermissions,
            String extraArgs,
            boolean continueLastSession,
            String conversation) {
        List<String> command = new ArrayList<>();
        String effectiveCliPath = (cliPath != null && !cliPath.isBlank()) ? cliPath.trim() : "agy";
        String resolvedCliPath = pathResolver.resolveCliPath(effectiveCliPath);
        command.add(resolvedCliPath);

        String normalizedConversation =
                (conversation != null && !conversation.isBlank()) ? conversation.trim() : null;

        boolean hasContinue = false;
        boolean hasConversation = false;
        boolean hasSkipPerms = false;
        boolean hasModel = false;
        boolean hasEffort = false;
        boolean hasOutputFormat = false;
        List<String> extraTokens = new ArrayList<>();

        if (extraArgs != null && !extraArgs.isBlank()) {
            for (String token : extraArgs.trim().split("\\s+")) {
                if (!token.isBlank()) {
                    if (isContinueFlag(token)) {
                        hasContinue = true;
                    }
                    if ("--conversation".equals(token) || token.startsWith("--conversation=")) {
                        hasConversation = true;
                    }
                    if ("--dangerously-skip-permissions".equals(token)
                            || token.startsWith("--dangerously-skip-permissions=")) {
                        hasSkipPerms = true;
                    }
                    if ("--model".equals(token) || token.startsWith("--model=")) {
                        hasModel = true;
                    }
                    if ("--effort".equals(token) || token.startsWith("--effort=")) {
                        hasEffort = true;
                    }
                    if ("--output-format".equals(token) || token.startsWith("--output-format=")) {
                        hasOutputFormat = true;
                    }
                    extraTokens.add(token);
                }
            }
        }

        boolean useConversation = normalizedConversation != null || hasConversation;
        if (useConversation && hasContinue) {
            LOGGER.warning(
                    "Both --conversation and -c/--continue were supplied; prioritizing"
                            + " --conversation and stripping conflicting -c/--continue from"
                            + " extra_args");
            extraTokens.removeIf(DefaultAntigravityProcessRunner::isContinueFlag);
        }

        if (normalizedConversation != null && !hasConversation) {
            command.add("--conversation");
            command.add(normalizedConversation);
        } else if (!useConversation && continueLastSession && !hasContinue) {
            command.add("-c");
        }

        if (!hasOutputFormat) {
            command.add("--output-format");
            command.add("stream-json");
        }
        if (dangerouslySkipPermissions && !hasSkipPerms) {
            command.add("--dangerously-skip-permissions");
        }
        if (model != null && !model.isBlank() && !hasModel) {
            command.add("--model");
            command.add(model.trim());
        }
        if (effort != null && !effort.isBlank() && !hasEffort) {
            command.add("--effort");
            command.add(effort.trim());
        }
        command.addAll(extraTokens);
        command.add("-p");
        command.add(prompt != null ? prompt : "");
        return command;
    }

    /**
     * Backward-compatible overload of {@link #buildCommand} without an explicit reasoning effort.
     */
    List<String> buildCommand(
            String cliPath,
            String prompt,
            String model,
            boolean dangerouslySkipPermissions,
            String extraArgs,
            boolean continueLastSession,
            String conversation) {
        return buildCommand(
                cliPath,
                prompt,
                model,
                null,
                dangerouslySkipPermissions,
                extraArgs,
                continueLastSession,
                conversation);
    }

    /**
     * Backward-compatible overload of {@link #buildCommand} without an explicit conversation ID or
     * reasoning effort.
     */
    List<String> buildCommand(
            String cliPath,
            String prompt,
            String model,
            boolean dangerouslySkipPermissions,
            String extraArgs,
            boolean continueLastSession) {
        return buildCommand(
                cliPath,
                prompt,
                model,
                null,
                dangerouslySkipPermissions,
                extraArgs,
                continueLastSession,
                null);
    }

    private static boolean isContinueFlag(String token) {
        return "-c".equals(token) || "--continue".equals(token) || token.startsWith("--continue=");
    }

    @Override
    public AntigravityExecutionResult execute(AntigravityExecutionRequest request) {
        if (request == null) {
            return new AntigravityExecutionResult(
                    -1,
                    "",
                    "Execution request cannot be null.",
                    false,
                    false,
                    "Execution request cannot be null.",
                    AntigravityTimeoutReason.NONE,
                    null,
                    null,
                    null);
        }

        int effectiveHardTimeoutSeconds =
                request.hardTimeoutSeconds() > 0
                        ? request.hardTimeoutSeconds()
                        : InvokeAntigravityCliTool.DEFAULT_TIMEOUT_SECONDS;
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
                        request.dangerouslySkipPermissions(),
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
                "Launching Antigravity CLI process: command={0}, workingDir={1},"
                        + " hardTimeout={2}s, idleTimeout={3}s, model={4}, effort={5},"
                        + " continueLastSession={6}, conversation={7}",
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
                process.getOutputStream().close();
            } catch (IOException ignored) {
            }
        } catch (IOException e) {
            LOGGER.log(
                    Level.SEVERE, "Failed to launch Antigravity CLI process: " + command.get(0), e);
            String diagnostic = buildLaunchFailureDiagnostic(command.get(0), e);
            return new AntigravityExecutionResult(
                    -1,
                    "",
                    diagnostic,
                    false,
                    false,
                    diagnostic,
                    AntigravityTimeoutReason.NONE,
                    request.conversation(),
                    null,
                    null);
        }

        StringBuilder stdoutBuilder = new StringBuilder();
        StringBuilder stderrBuilder = new StringBuilder();
        AntigravityStreamEventParser streamParser =
                new AntigravityStreamEventParser(request.onConversationIdDiscovered());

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
                                        "Error reading stdout from Antigravity CLI process",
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
                                        "Error reading stderr from Antigravity CLI process",
                                        e);
                            }
                        });

        long hardTimeoutNanos = TimeUnit.SECONDS.toNanos(effectiveHardTimeoutSeconds);
        long idleTimeoutNanos = TimeUnit.SECONDS.toNanos(effectiveIdleTimeoutSeconds);
        long hardDeadlineNanos = startNanos + hardTimeoutNanos;
        long sliceNanos = TimeUnit.MILLISECONDS.toNanos(WATCHDOG_SLICE_MILLIS);

        AntigravityTimeoutReason timeoutReason = AntigravityTimeoutReason.NONE;
        try {
            while (true) {
                long now = System.nanoTime();
                long hardRemaining = hardDeadlineNanos - now;
                if (hardRemaining <= 0) {
                    timeoutReason = AntigravityTimeoutReason.HARD_TIMEOUT;
                    break;
                }
                long idleElapsed = now - lastActivityNanos.get();
                long idleRemaining = idleTimeoutNanos - idleElapsed;
                if (idleRemaining <= 0) {
                    timeoutReason = AntigravityTimeoutReason.IDLE_TIMEOUT;
                    break;
                }
                long waitNanos = Math.min(sliceNanos, Math.min(hardRemaining, idleRemaining));
                if (process.waitFor(Math.max(1L, waitNanos), TimeUnit.NANOSECONDS)) {
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.log(Level.WARNING, "Antigravity CLI execution thread was interrupted", e);
            destroyForciblyWithDescendants(process);
            awaitStreamsQuietly(stdoutFuture, stderrFuture, 1);
            AntigravityStreamSummary summary = streamParser.snapshot();
            String conversationId =
                    summary.conversationId() != null
                            ? summary.conversationId()
                            : request.conversation();
            return new AntigravityExecutionResult(
                    -1,
                    snapshotBuffer(stdoutBuilder),
                    snapshotBuffer(stderrBuilder),
                    false,
                    false,
                    "Antigravity CLI execution was interrupted.",
                    AntigravityTimeoutReason.NONE,
                    conversationId,
                    summary.lastStageSummary(),
                    summary);
        }

        if (timeoutReason != AntigravityTimeoutReason.NONE) {
            long elapsedSeconds =
                    Math.max(1L, TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startNanos));
            long idleSeconds =
                    Math.max(
                            1L,
                            TimeUnit.NANOSECONDS.toSeconds(
                                    System.nanoTime() - lastActivityNanos.get()));
            AntigravityStreamSummary preKillSummary = streamParser.snapshot();
            LOGGER.log(
                    Level.WARNING,
                    "Antigravity CLI execution timed out: reason={0}, elapsed={1}s, idle={2}s,"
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

            AntigravityStreamSummary summary = streamParser.snapshot();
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

            return new AntigravityExecutionResult(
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
        AntigravityStreamSummary summary = streamParser.snapshot();

        int exitCode = process.exitValue();
        String stdout = snapshotBuffer(stdoutBuilder).trim();
        String stderr = snapshotBuffer(stderrBuilder).trim();
        boolean streamReportedFailure =
                summary.terminalStatus() != null
                        && !summary.terminalStatus().isBlank()
                        && !"SUCCESS".equalsIgnoreCase(summary.terminalStatus());
        boolean success = (exitCode == 0) && !streamReportedFailure;

        String errorMsg = null;
        if (!success) {
            if (summary.terminalError() != null && !summary.terminalError().isBlank()) {
                errorMsg = summary.terminalError();
            } else if (!stderr.isBlank()) {
                errorMsg = stderr;
            } else if (streamReportedFailure) {
                errorMsg =
                        "Antigravity CLI ended with status="
                                + summary.terminalStatus()
                                + " (exitCode="
                                + exitCode
                                + ")";
            } else {
                errorMsg = "Antigravity CLI exited with non-zero code " + exitCode;
            }
        }

        String capturedConversationId =
                summary.conversationId() != null
                        ? summary.conversationId()
                        : request.conversation();

        LOGGER.log(
                Level.INFO,
                "Antigravity CLI process completed: exitCode={0}, success={1}, conversationId={2},"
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

        return new AntigravityExecutionResult(
                exitCode,
                stdout,
                stderr,
                false,
                success,
                errorMsg,
                AntigravityTimeoutReason.NONE,
                capturedConversationId,
                summary.lastStageSummary(),
                summary);
    }

    /**
     * Legacy 7-arg execution entry point delegating to {@link #execute(AntigravityExecutionRequest)}
     * with {@code continueLastSession=false} for strict session isolation.
     */
    @Override
    public AntigravityExecutionResult execute(
            String cliPath,
            String prompt,
            Path workingDirectory,
            String model,
            int timeoutSeconds,
            boolean dangerouslySkipPermissions,
            String extraArgs) {
        return execute(
                cliPath,
                prompt,
                workingDirectory,
                model,
                null,
                timeoutSeconds,
                dangerouslySkipPermissions,
                extraArgs,
                false,
                null);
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
                        "Antigravity CLI process did not exit within {0}s after SIGTERM;"
                                + " escalating to destroyForcibly (SIGKILL)",
                        graceSeconds);
                destroyForciblyWithDescendants(process);
            } else {
                // Ensure no orphaned child processes linger after parent SIGTERM exit
                destroyStrayDescendants(process);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            destroyForciblyWithDescendants(process);
        } catch (Exception e) {
            LOGGER.log(Level.FINE, "Error during graceful termination of Antigravity CLI", e);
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
            AntigravityTimeoutReason reason,
            int hardTimeoutSeconds,
            int idleTimeoutSeconds,
            long elapsedSeconds,
            long idleSeconds,
            String conversationId,
            String lastStageSummary) {
        StringBuilder msg = new StringBuilder();
        if (reason == AntigravityTimeoutReason.IDLE_TIMEOUT) {
            msg.append("Antigravity CLI idle timeout: no stream-json activity for ")
                    .append(idleSeconds)
                    .append("s (limit ")
                    .append(idleTimeoutSeconds)
                    .append("s, elapsed ")
                    .append(elapsedSeconds)
                    .append("s).");
        } else {
            msg.append("Antigravity CLI execution timed out after ")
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
            return "Failed to start Antigravity CLI process ('"
                    + binaryPath
                    + "'): Executable not found. Please ensure Google Antigravity CLI is installed,"
                    + " ensure $HOME/.local/bin is in your PATH, or configure the 'cli_path'"
                    + " setting.";
        }
        return "Failed to start Antigravity CLI process ('" + binaryPath + "'): " + errorMsg;
    }
}
