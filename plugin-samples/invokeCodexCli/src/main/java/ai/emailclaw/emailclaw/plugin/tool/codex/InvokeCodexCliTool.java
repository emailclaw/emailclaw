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

import ai.emailclaw.emailclaw.model.AgentConfiguration;
import ai.emailclaw.emailclaw.model.AgentInfo;
import ai.emailclaw.emailclaw.model.ProjectInfo;
import ai.emailclaw.emailclaw.plugin.PluginContext;
import ai.emailclaw.emailclaw.service.ToolRuntimeContext;
import ai.emailclaw.emailclaw.util.FileNameUtils;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Execution tool for Codex CLI.
 *
 * <p>Exposes the {@code invokeCodexCli} tool to AgentScope Java agents, allowing autonomous
 * agents to invoke the Codex CLI non-interactively via {@code codex exec --json [OPTIONS]
 * [PROMPT]} with strict per-session/per-project isolation, live {@code thread_id} discovery
 * caching, and dual-layer timeouts (inactivity heartbeat watchdog + wall-clock hard limit aligned
 * with {@link AgentConfiguration#effectiveTaskExecutionTimeoutSeconds()}).
 */
public class InvokeCodexCliTool {

    private static final Logger LOGGER = Logger.getLogger(InvokeCodexCliTool.class.getName());

    public static final String DEFAULT_CLI_PATH = "codex";
    public static final int DEFAULT_TIMEOUT_SECONDS = 1800;
    public static final int DEFAULT_IDLE_TIMEOUT_SECONDS = 180;
    public static final Set<String> ALLOWED_EFFORTS =
            Set.of("none", "minimal", "low", "medium", "high", "xhigh");

    private volatile PluginContext context;
    private final CodexProcessRunner processRunner;
    private final String defaultCliPath;
    private final int defaultTimeoutSeconds;
    private final int defaultIdleTimeoutSeconds;
    private final CodexSessionCache sessionCache;

    /**
     * Constructs the tool with the framework plugin context, default process runner, and standard
     * settings.
     *
     * @param context Framework plugin context
     */
    public InvokeCodexCliTool(PluginContext context) {
        this(
                context,
                new DefaultCodexProcessRunner(),
                DEFAULT_CLI_PATH,
                DEFAULT_TIMEOUT_SECONDS,
                DEFAULT_IDLE_TIMEOUT_SECONDS,
                new CodexSessionCache());
    }

    /**
     * Dependency-injected constructor with custom path resolver adhering to Pure DI.
     *
     * @param context Framework plugin context
     * @param pathResolver Strategy for locating Codex CLI executable
     */
    public InvokeCodexCliTool(PluginContext context, CodexPathResolver pathResolver) {
        this(
                context,
                new DefaultCodexProcessRunner(pathResolver),
                DEFAULT_CLI_PATH,
                DEFAULT_TIMEOUT_SECONDS,
                DEFAULT_IDLE_TIMEOUT_SECONDS,
                new CodexSessionCache());
    }

    /**
     * Backward-compatible dependency-injected constructor adhering to the Pure DI pattern.
     *
     * @param context Framework plugin context
     * @param processRunner Strategy runner for executing the CLI process
     * @param defaultCliPath Default executable binary path (defaults to 'codex')
     * @param defaultTimeoutSeconds Default hard wall-clock timeout in seconds (defaults to 1800)
     */
    public InvokeCodexCliTool(
            PluginContext context,
            CodexProcessRunner processRunner,
            String defaultCliPath,
            int defaultTimeoutSeconds) {
        this(
                context,
                processRunner,
                defaultCliPath,
                defaultTimeoutSeconds,
                DEFAULT_IDLE_TIMEOUT_SECONDS,
                new CodexSessionCache());
    }

    /**
     * Full dependency-injected constructor adhering to the Pure DI pattern.
     *
     * @param context Framework plugin context
     * @param processRunner Strategy runner for executing the CLI process
     * @param defaultCliPath Default executable binary path (defaults to 'codex')
     * @param defaultTimeoutSeconds Default hard wall-clock timeout in seconds (defaults to 1800)
     * @param defaultIdleTimeoutSeconds Default inactivity heartbeat timeout in seconds (defaults
     *     to 180)
     * @param sessionCache Pure DI session cache mapping {@code projectId::sessionId} to Codex
     *     {@code thread_id}
     */
    public InvokeCodexCliTool(
            PluginContext context,
            CodexProcessRunner processRunner,
            String defaultCliPath,
            int defaultTimeoutSeconds,
            int defaultIdleTimeoutSeconds,
            CodexSessionCache sessionCache) {
        this.context = context;
        this.processRunner =
                processRunner != null ? processRunner : new DefaultCodexProcessRunner();
        this.defaultCliPath =
                defaultCliPath != null && !defaultCliPath.isBlank()
                        ? defaultCliPath
                        : DEFAULT_CLI_PATH;
        this.defaultTimeoutSeconds =
                defaultTimeoutSeconds > 0 ? defaultTimeoutSeconds : DEFAULT_TIMEOUT_SECONDS;
        this.defaultIdleTimeoutSeconds =
                defaultIdleTimeoutSeconds > 0
                        ? defaultIdleTimeoutSeconds
                        : DEFAULT_IDLE_TIMEOUT_SECONDS;
        this.sessionCache = sessionCache != null ? sessionCache : new CodexSessionCache();
        LOGGER.fine("InvokeCodexCliTool initialized");
    }

    /**
     * Sets or updates the plugin context.
     *
     * @param context Framework plugin context
     */
    public void setContext(PluginContext context) {
        this.context = context;
    }

    /**
     * Executes the Codex CLI using {@code codex exec --json [OPTIONS] [PROMPT]} with session
     * isolation and dual-layer timeouts.
     *
     * @param runtimeContext Per-call AgentScope runtime context (injected automatically, not an LLM
     *     parameter)
     * @param prompt The task description or prompt to send to Codex CLI
     * @param cliPath Optional executable path for codex (defaults to 'codex')
     * @param model Optional model name override (passed via {@code -m})
     * @param effort Optional reasoning effort override (passed via {@code -c
     *     model_reasoning_effort="<effort>"}: none|minimal|low|medium|high|xhigh)
     * @param sandbox Optional sandbox mode policy (passed via {@code -s})
     * @param timeoutSeconds Optional hard wall-clock execution timeout in seconds (inherits {@link
     *     AgentConfiguration#effectiveTaskExecutionTimeoutSeconds()} when omitted)
     * @param idleTimeoutSeconds Optional inactivity heartbeat timeout in seconds (defaults to 180)
     * @param extraArgs Optional additional command-line arguments to pass to the codex binary
     * @param continueLastSession Explicitly continue the external most recent session ({@code
     *     resume --last}); defaults to {@code false} for strict session isolation
     * @param conversation Optional previous Codex session/thread ID to resume via {@code codex exec
     *     resume [OPTIONS] <SESSION_ID> [PROMPT]}
     * @param newSession Set {@code true} to force a brand-new isolated Codex thread even if the
     *     current Emailclaw session already has a cached {@code thread_id}
     * @return Structured {@link ToolResultBlock} containing output text, execution state, and
     *     metadata
     */
    @Tool(
            name = "invokeCodexCli",
            description =
                    "Invoke Codex CLI using 'codex exec --json [OPTIONS] [PROMPT]' to execute"
                            + " coding tasks, analyze code, explain files, or apply project"
                            + " modifications non-interactively, returning structured JSON results"
                            + " (including thread_id for resumption). Supports optional model"
                            + " (-m/--model), effort (-c model_reasoning_effort=<none|minimal|low|"
                            + "medium|high|xhigh>), dual-layer timeouts (idle_timeout_seconds"
                            + " inactivity watchdog + timeout_seconds hard wall-clock limit), and"
                            + " strict per-session isolation. Session selection rules: (1) On the"
                            + " first call in a new Emailclaw project or session without a"
                            + " historical codex thread_id, start a brand-new isolated thread (do"
                            + " NOT pass resume or --last). (2) Within the same Emailclaw session,"
                            + " if a thread_id exists in history (or was cached from a prior turn"
                            + " or timed-out run), resume it via conversation (codex exec resume"
                            + " <SESSION_ID>). (3) Pass continue_last_session=true (resume --last)"
                            + " ONLY when the user explicitly requests --last. (4) Set"
                            + " new_session=true to force a fresh thread.")
    public ToolResultBlock invokeCodexCli(
            RuntimeContext runtimeContext,
            @ToolParam(
                            name = "prompt",
                            description = "The task description or prompt to send to Codex CLI.")
                    String prompt,
            @ToolParam(
                            name = "cli_path",
                            description =
                                    "Optional executable path for codex. If omitted, defaults to"
                                            + " 'codex'.",
                            required = false)
                    String cliPath,
            @ToolParam(
                            name = "model",
                            description =
                                    "Optional model for the current Codex CLI session to pass via"
                                            + " -m/--model (e.g. 'gpt-5', 'o3-mini'). Omit or leave"
                                            + " empty to use the Codex default model.",
                            required = false)
                    String model,
            @ToolParam(
                            name = "effort",
                            description =
                                    "Optional reasoning effort for the current Codex CLI session to"
                                            + " pass via -c model_reasoning_effort=\"<effort>\""
                                            + " (none|minimal|low|medium|high|xhigh). Omit or leave"
                                            + " empty to use the Codex default effort.",
                            required = false)
                    String effort,
            @ToolParam(
                            name = "sandbox",
                            description =
                                    "Optional sandbox policy mode (e.g. 'read-only',"
                                            + " 'workspace-write', 'danger-full-access'). Only"
                                            + " applied when starting a new session.",
                            required = false)
                    String sandbox,
            @ToolParam(
                            name = "timeout_seconds",
                            description =
                                    "Optional hard wall-clock execution timeout in seconds. When"
                                            + " omitted, inherits the active agent's"
                                            + " taskExecutionTimeoutSeconds (default 1800s).",
                            required = false)
                    Integer timeoutSeconds,
            @ToolParam(
                            name = "idle_timeout_seconds",
                            description =
                                    "Optional inactivity timeout in seconds with zero JSONL"
                                            + " activity events before terminating a stalled"
                                            + " process (default 180s).",
                            required = false)
                    Integer idleTimeoutSeconds,
            @ToolParam(
                            name = "extra_args",
                            description =
                                    "Optional additional command-line arguments to pass to the"
                                            + " codex binary. Do not include resume or --last"
                                            + " unless explicitly requested by the user.",
                            required = false)
                    String extraArgs,
            @ToolParam(
                            name = "continue_last_session",
                            description =
                                    "Whether to pass 'resume --last' to continue the globally most"
                                            + " recent external Codex session. Defaults to false"
                                            + " for strict project/session isolation. Set true"
                                            + " ONLY when the user explicitly requests --last.",
                            required = false)
                    Boolean continueLastSession,
            @ToolParam(
                            name = "conversation",
                            description =
                                    "Optional previous Codex thread_id from the current Emailclaw"
                                            + " session to resume via 'codex exec resume"
                                            + " [OPTIONS] <SESSION_ID> [PROMPT]'. Takes precedence"
                                            + " over --last. Omit to start a fresh isolated"
                                            + " thread (or auto-resume cached thread ID).",
                            required = false)
                    String conversation,
            @ToolParam(
                            name = "new_session",
                            description =
                                    "Set true to explicitly force a brand-new isolated Codex"
                                            + " thread even if this Emailclaw session already has"
                                            + " a cached thread_id (default false).",
                            required = false)
                    Boolean newSession) {
        String normalizedModel = (model != null && !model.isBlank()) ? model.trim() : null;
        String normalizedEffort =
                (effort != null && !effort.isBlank())
                        ? effort.trim().toLowerCase(Locale.ROOT)
                        : null;
        String normalizedConversation =
                (conversation != null && !conversation.isBlank()) ? conversation.trim() : null;
        boolean forceNewSession = Boolean.TRUE.equals(newSession);
        String sessionScopeKey = resolveSessionScopeKey(runtimeContext);

        String effectiveConversation = null;
        boolean effectiveContinue = false;
        String sessionModeLabel;
        if (forceNewSession) {
            if (sessionScopeKey != null) {
                sessionCache.remove(sessionScopeKey);
            }
            sessionModeLabel = "forced_new_session";
        } else if (normalizedConversation != null) {
            effectiveConversation = normalizedConversation;
            sessionModeLabel = "explicit_conversation";
        } else if (Boolean.TRUE.equals(continueLastSession)) {
            effectiveContinue = true;
            sessionModeLabel = "explicit_continue_last";
        } else {
            String cachedConversationId =
                    sessionScopeKey != null ? sessionCache.get(sessionScopeKey) : null;
            if (cachedConversationId != null) {
                effectiveConversation = cachedConversationId;
                sessionModeLabel = "cached_session_resume";
                LOGGER.log(
                        Level.INFO,
                        "Resuming cached Codex CLI thread_id={0} for Emailclaw session scope={1}",
                        new Object[] {cachedConversationId, sessionScopeKey});
            } else {
                sessionModeLabel = "isolated_new_session";
            }
        }

        LOGGER.log(
                Level.INFO,
                "InvokeCodexCli tool call initiated: promptLength={0}, model={1}, effort={2},"
                        + " sandbox={3}, sessionMode={4}, continueLastSession={5},"
                        + " conversation={6}, scopeKey={7}",
                new Object[] {
                    prompt != null ? prompt.length() : 0,
                    normalizedModel,
                    normalizedEffort,
                    sandbox,
                    sessionModeLabel,
                    effectiveContinue,
                    effectiveConversation,
                    sessionScopeKey
                });

        if (prompt == null || prompt.isBlank()) {
            LOGGER.warning("InvokeCodexCli tool call rejected: prompt is empty");
            return ToolResultBlock.builder()
                    .output(
                            TextBlock.builder()
                                    .text(
                                            CodexJsonUtils.createErrorJson(
                                                    "Prompt cannot be empty or blank.", -1))
                                    .build())
                    .state(ToolResultState.ERROR)
                    .metadata(Map.of("exitCode", -1, "error", "Prompt cannot be empty or blank."))
                    .build();
        }

        if (normalizedEffort != null && !ALLOWED_EFFORTS.contains(normalizedEffort)) {
            String errorMsg =
                    "Invalid effort value '"
                            + effort
                            + "'. Allowed values are: none, minimal, low, medium, high, xhigh.";
            LOGGER.log(Level.WARNING, "InvokeCodexCli tool call rejected: {0}", errorMsg);
            return ToolResultBlock.builder()
                    .output(
                            TextBlock.builder()
                                    .text(CodexJsonUtils.createErrorJson(errorMsg, -1))
                                    .build())
                    .state(ToolResultState.ERROR)
                    .metadata(Map.of("exitCode", -1, "error", errorMsg))
                    .build();
        }

        Path targetWorkingDir = getProjectOrWorkspaceBase(runtimeContext);
        int effectiveHardTimeout =
                resolveEffectiveHardTimeoutSeconds(runtimeContext, timeoutSeconds);
        int requestedIdleTimeout =
                (idleTimeoutSeconds != null && idleTimeoutSeconds > 0)
                        ? idleTimeoutSeconds
                        : defaultIdleTimeoutSeconds;
        int effectiveIdleTimeout = Math.min(requestedIdleTimeout, effectiveHardTimeout);
        String actualCliPath =
                (cliPath != null && !cliPath.isBlank()) ? cliPath.trim() : defaultCliPath;

        LOGGER.log(
                Level.INFO,
                "Launching Codex CLI tool execution: cliPath={0}, workingDir={1},"
                        + " hardTimeout={2}s, idleTimeout={3}s, model={4}, effort={5},"
                        + " sandbox={6}, continueLastSession={7}, conversation={8}",
                new Object[] {
                    actualCliPath,
                    targetWorkingDir,
                    effectiveHardTimeout,
                    effectiveIdleTimeout,
                    normalizedModel,
                    normalizedEffort,
                    sandbox,
                    effectiveContinue,
                    effectiveConversation
                });

        Consumer<String> onConversationIdDiscovered =
                discoveredId -> {
                    if (sessionScopeKey != null
                            && discoveredId != null
                            && !discoveredId.isBlank()) {
                        sessionCache.put(sessionScopeKey, discoveredId.trim());
                    }
                };

        CodexExecutionRequest request =
                new CodexExecutionRequest(
                        actualCliPath,
                        prompt,
                        targetWorkingDir,
                        normalizedModel,
                        normalizedEffort,
                        sandbox,
                        effectiveHardTimeout,
                        effectiveIdleTimeout,
                        extraArgs,
                        effectiveContinue,
                        effectiveConversation,
                        onConversationIdDiscovered);

        CodexExecutionResult result = processRunner.execute(request);

        String capturedConversationId =
                resolveCapturedConversationId(result, effectiveConversation);
        if (sessionScopeKey != null && capturedConversationId != null) {
            sessionCache.put(sessionScopeKey, capturedConversationId);
        }

        LOGGER.log(
                Level.INFO,
                "Codex CLI tool execution completed: success={0}, exitCode={1}, timedOut={2},"
                        + " timeoutReason={3}, conversationId={4}",
                new Object[] {
                    result.success(),
                    result.exitCode(),
                    result.timedOut(),
                    result.timeoutReason(),
                    capturedConversationId
                });

        if (result.timedOut()) {
            CodexTimeoutReason timeoutReason =
                    result.timeoutReason() != null
                            ? result.timeoutReason()
                            : CodexTimeoutReason.HARD_TIMEOUT;
            String timeoutMessage =
                    result.error() != null && !result.error().isBlank()
                            ? result.error()
                            : "Codex CLI execution timed out after "
                                    + effectiveHardTimeout
                                    + " seconds.";
            String partialResponseTail =
                    result.streamSummary() != null
                            ? result.streamSummary().accumulatedText()
                            : null;
            String timeoutJson =
                    CodexJsonUtils.createTimeoutJson(
                            timeoutReason,
                            timeoutMessage,
                            effectiveHardTimeout,
                            effectiveIdleTimeout,
                            capturedConversationId,
                            result.lastStageSummary(),
                            partialResponseTail);

            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("exitCode", -1);
            metadata.put("timedOut", true);
            metadata.put("timeoutReason", timeoutReason.name());
            metadata.put("resumable", capturedConversationId != null);
            metadata.put("hardTimeoutSeconds", effectiveHardTimeout);
            metadata.put("idleTimeoutSeconds", effectiveIdleTimeout);
            metadata.put("workingDirectory", targetWorkingDir.toString());
            if (capturedConversationId != null) {
                metadata.put("conversationId", capturedConversationId);
            }
            if (result.lastStageSummary() != null && !result.lastStageSummary().isBlank()) {
                metadata.put("lastStageSummary", result.lastStageSummary());
            }

            return ToolResultBlock.builder()
                    .output(TextBlock.builder().text(timeoutJson).build())
                    .state(ToolResultState.ERROR)
                    .metadata(Map.copyOf(metadata))
                    .build();
        }

        if (!result.success()) {
            String error =
                    result.error() != null && !result.error().isBlank()
                            ? result.error()
                            : "Codex CLI execution failed with exit code " + result.exitCode();
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("exitCode", result.exitCode());
            metadata.put("timedOut", false);
            metadata.put("workingDirectory", targetWorkingDir.toString());
            if (capturedConversationId != null) {
                metadata.put("conversationId", capturedConversationId);
            }
            if (result.lastStageSummary() != null && !result.lastStageSummary().isBlank()) {
                metadata.put("lastStageSummary", result.lastStageSummary());
            }

            return ToolResultBlock.builder()
                    .output(
                            TextBlock.builder()
                                    .text(
                                            CodexJsonUtils.createErrorJson(
                                                    error,
                                                    result.exitCode(),
                                                    capturedConversationId,
                                                    result.lastStageSummary()))
                                    .build())
                    .state(ToolResultState.ERROR)
                    .metadata(Map.copyOf(metadata))
                    .build();
        }

        String cleanJson = resolveSuccessPayload(result);
        if (capturedConversationId != null) {
            LOGGER.log(
                    Level.INFO,
                    "Codex CLI returned session/thread ID: {0}",
                    capturedConversationId);
        }

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("exitCode", result.exitCode());
        metadata.put("timedOut", false);
        metadata.put("timeoutReason", CodexTimeoutReason.NONE.name());
        metadata.put("hardTimeoutSeconds", effectiveHardTimeout);
        metadata.put("idleTimeoutSeconds", effectiveIdleTimeout);
        metadata.put("workingDirectory", targetWorkingDir.toString());
        if (capturedConversationId != null) {
            metadata.put("conversationId", capturedConversationId);
        }
        if (result.lastStageSummary() != null && !result.lastStageSummary().isBlank()) {
            metadata.put("lastStageSummary", result.lastStageSummary());
        }

        return ToolResultBlock.builder()
                .output(TextBlock.builder().text(cleanJson).build())
                .state(ToolResultState.SUCCESS)
                .metadata(Map.copyOf(metadata))
                .build();
    }

    /**
     * Backward-compatible Java convenience overload without {@link RuntimeContext}, {@code
     * idleTimeoutSeconds}, or {@code newSession}.
     */
    public ToolResultBlock invokeCodexCli(
            String prompt,
            String cliPath,
            String model,
            String effort,
            String sandbox,
            Integer timeoutSeconds,
            String extraArgs,
            Boolean continueLastSession,
            String conversation) {
        return invokeCodexCli(
                null,
                prompt,
                cliPath,
                model,
                effort,
                sandbox,
                timeoutSeconds,
                null,
                extraArgs,
                continueLastSession,
                conversation,
                null);
    }

    private String resolveSuccessPayload(CodexExecutionResult result) {
        String clean = CodexJsonUtils.extractCleanJson(result.stdout());
        if (!"{}".equals(clean)) {
            return clean;
        }
        if (result.streamSummary() != null
                && result.streamSummary().finalResultJson() != null
                && !result.streamSummary().finalResultJson().isBlank()) {
            return result.streamSummary().finalResultJson();
        }
        return clean;
    }

    private String resolveCapturedConversationId(
            CodexExecutionResult result, String fallbackConversation) {
        if (result.conversationId() != null && !result.conversationId().isBlank()) {
            return result.conversationId().trim();
        }
        String fromStdout = CodexJsonUtils.extractConversationId(result.stdout());
        if (fromStdout != null && !fromStdout.isBlank()) {
            return fromStdout.trim();
        }
        if (fallbackConversation != null && !fallbackConversation.isBlank()) {
            return fallbackConversation.trim();
        }
        return null;
    }

    private String resolveSessionScopeKey(RuntimeContext runtimeContext) {
        String sessionId = null;
        if (runtimeContext != null
                && runtimeContext.getSessionId() != null
                && !runtimeContext.getSessionId().isBlank()) {
            sessionId = runtimeContext.getSessionId().trim();
        } else if (context != null
                && context.chatService() != null
                && context.chatService().toolRuntimeContext() != null) {
            String activeSessionId =
                    context.chatService().toolRuntimeContext().getActiveSessionId();
            if (activeSessionId != null && !activeSessionId.isBlank()) {
                sessionId = activeSessionId.trim();
            }
        }
        if (sessionId == null) {
            return null;
        }
        String projectId = resolveActiveProjectId(runtimeContext);
        return projectId + "::" + sessionId;
    }

    private String resolveActiveProjectId(RuntimeContext runtimeContext) {
        if (runtimeContext != null) {
            ProjectInfo fromRuntime = runtimeContext.get(ProjectInfo.class);
            if (fromRuntime != null) {
                return fromRuntime.getId();
            }
            String idAttr = runtimeContext.get("projectId", String.class);
            if (idAttr != null && !idAttr.isBlank()) {
                return idAttr.trim();
            }
        }
        if (context != null
                && context.chatService() != null
                && context.chatService().toolRuntimeContext() != null) {
            ToolRuntimeContext toolRuntimeContext = context.chatService().toolRuntimeContext();
            return toolRuntimeContext.currentProject().getId();
        }
        if (context != null && context.projectService() != null) {
            return context.projectService().currentDefault().getId();
        }
        return "default";
    }

    private int resolveEffectiveHardTimeoutSeconds(
            RuntimeContext runtimeContext, Integer explicitTimeoutSeconds) {
        if (explicitTimeoutSeconds != null && explicitTimeoutSeconds > 0) {
            return explicitTimeoutSeconds;
        }
        AgentConfiguration agentConfig =
                runtimeContext != null ? runtimeContext.get(AgentConfiguration.class) : null;
        if (agentConfig == null && context != null && context.configManager() != null) {
            String agentId = resolveActiveAgentId(runtimeContext);
            if (agentId != null) {
                agentConfig = context.configManager().getAgentConfiguration(agentId);
            }
        }
        if (agentConfig != null) {
            return agentConfig.effectiveTaskExecutionTimeoutSeconds();
        }
        return defaultTimeoutSeconds;
    }

    private String resolveActiveAgentId(RuntimeContext runtimeContext) {
        if (runtimeContext != null) {
            AgentInfo fromRuntime = runtimeContext.get(AgentInfo.class);
            if (fromRuntime != null
                    && fromRuntime.getId() != null
                    && !fromRuntime.getId().isBlank()) {
                return fromRuntime.getId().trim();
            }
        }
        if (context != null
                && context.chatService() != null
                && context.chatService().toolRuntimeContext() != null) {
            AgentInfo currentAgent = context.chatService().toolRuntimeContext().currentAgent;
            if (currentAgent != null
                    && currentAgent.getId() != null
                    && !currentAgent.getId().isBlank()) {
                return currentAgent.getId().trim();
            }
        }
        if (context != null && context.agentService() != null) {
            AgentInfo defaultAgent = context.agentService().currentDefault();
            if (defaultAgent != null
                    && defaultAgent.getId() != null
                    && !defaultAgent.getId().isBlank()) {
                return defaultAgent.getId().trim();
            }
        }
        return null;
    }

    /**
     * Retrieves the base directory from the active session project or falls back to working
     * directory.
     */
    private Path getProjectOrWorkspaceBase(RuntimeContext runtimeContext) {
        if (runtimeContext != null) {
            ProjectInfo runtimeProject = runtimeContext.get(ProjectInfo.class);
            if (runtimeProject != null) {
                Path resolved = resolveDirectoryIfExists(runtimeProject.getBaseDirectory());
                if (resolved != null) {
                    return resolved;
                }
            }
        }
        if (context != null
                && context.chatService() != null
                && context.chatService().toolRuntimeContext() != null) {
            ProjectInfo project = context.chatService().toolRuntimeContext().currentProject();
            Path resolved = resolveDirectoryIfExists(project.getBaseDirectory());
            if (resolved != null) {
                return resolved;
            }
        }
        if (context != null && context.projectService() != null) {
            ProjectInfo project = context.projectService().currentDefault();
            Path resolved = resolveDirectoryIfExists(project.getBaseDirectory());
            if (resolved != null) {
                return resolved;
            }
        }
        return Paths.get(".").toAbsolutePath().normalize();
    }

    private static Path resolveDirectoryIfExists(String rawDirectory) {
        if (rawDirectory == null || rawDirectory.isBlank()) {
            return null;
        }
        Path projectDir =
                Paths.get(FileNameUtils.expandUserHome(rawDirectory)).toAbsolutePath().normalize();
        if (Files.exists(projectDir) && Files.isDirectory(projectDir)) {
            return projectDir;
        }
        return null;
    }
}
