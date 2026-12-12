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
package ai.emailclaw.emailclaw.plugin.tool.claude;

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
 * Execution tool for Claude Code CLI.
 *
 * <p>Exposes the {@code invokeClaudeCodeCli} tool to AgentScope Java agents, allowing autonomous
 * agents to invoke the Claude Code CLI non-interactively via {@code claude -p --output-format
 * stream-json --verbose [OPTIONS] [PROMPT]} with strict per-session/per-project isolation, live
 * {@code session_id} discovery caching, and dual-layer timeouts (inactivity heartbeat watchdog +
 * wall-clock hard limit aligned with {@link
 * AgentConfiguration#effectiveTaskExecutionTimeoutSeconds()}).
 */
public class InvokeClaudeCodeCliTool {

    private static final Logger LOGGER = Logger.getLogger(InvokeClaudeCodeCliTool.class.getName());

    public static final String DEFAULT_CLI_PATH = "claude";
    public static final int DEFAULT_TIMEOUT_SECONDS = 1800;
    public static final int DEFAULT_IDLE_TIMEOUT_SECONDS = 180;
    public static final Set<String> ALLOWED_EFFORTS =
            Set.of("low", "medium", "high", "xhigh", "max");

    private volatile PluginContext context;
    private final ClaudeCodeProcessRunner processRunner;
    private final String defaultCliPath;
    private final int defaultTimeoutSeconds;
    private final int defaultIdleTimeoutSeconds;
    private final ClaudeCodeSessionCache sessionCache;

    /**
     * Constructs the tool with the framework plugin context, default process runner, and standard
     * settings.
     *
     * @param context Framework plugin context
     */
    public InvokeClaudeCodeCliTool(PluginContext context) {
        this(
                context,
                new DefaultClaudeCodeProcessRunner(),
                DEFAULT_CLI_PATH,
                DEFAULT_TIMEOUT_SECONDS,
                DEFAULT_IDLE_TIMEOUT_SECONDS,
                new ClaudeCodeSessionCache());
    }

    /**
     * Dependency-injected constructor with custom path resolver adhering to Pure DI.
     *
     * @param context Framework plugin context
     * @param pathResolver Strategy for locating Claude Code CLI executable
     */
    public InvokeClaudeCodeCliTool(PluginContext context, ClaudeCodePathResolver pathResolver) {
        this(
                context,
                new DefaultClaudeCodeProcessRunner(pathResolver),
                DEFAULT_CLI_PATH,
                DEFAULT_TIMEOUT_SECONDS,
                DEFAULT_IDLE_TIMEOUT_SECONDS,
                new ClaudeCodeSessionCache());
    }

    /**
     * Backward-compatible dependency-injected constructor adhering to the Pure DI pattern.
     *
     * @param context Framework plugin context
     * @param processRunner Strategy runner for executing the CLI process
     * @param defaultCliPath Default executable binary path (defaults to 'claude')
     * @param defaultTimeoutSeconds Default hard wall-clock timeout in seconds (defaults to 1800)
     */
    public InvokeClaudeCodeCliTool(
            PluginContext context,
            ClaudeCodeProcessRunner processRunner,
            String defaultCliPath,
            int defaultTimeoutSeconds) {
        this(
                context,
                processRunner,
                defaultCliPath,
                defaultTimeoutSeconds,
                DEFAULT_IDLE_TIMEOUT_SECONDS,
                new ClaudeCodeSessionCache());
    }

    /**
     * Full dependency-injected constructor adhering to the Pure DI pattern.
     *
     * @param context Framework plugin context
     * @param processRunner Strategy runner for executing the CLI process
     * @param defaultCliPath Default executable binary path (defaults to 'claude')
     * @param defaultTimeoutSeconds Default hard wall-clock timeout in seconds (defaults to 1800)
     * @param defaultIdleTimeoutSeconds Default inactivity heartbeat timeout in seconds (defaults
     *     to 180)
     * @param sessionCache Pure DI session cache mapping {@code projectId::sessionId} to Claude
     *     Code {@code session_id}
     */
    public InvokeClaudeCodeCliTool(
            PluginContext context,
            ClaudeCodeProcessRunner processRunner,
            String defaultCliPath,
            int defaultTimeoutSeconds,
            int defaultIdleTimeoutSeconds,
            ClaudeCodeSessionCache sessionCache) {
        this.context = context;
        this.processRunner =
                processRunner != null ? processRunner : new DefaultClaudeCodeProcessRunner();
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
        this.sessionCache = sessionCache != null ? sessionCache : new ClaudeCodeSessionCache();
        LOGGER.fine("InvokeClaudeCodeCliTool initialized");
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
     * Executes the Claude Code CLI using {@code claude -p --output-format stream-json --verbose
     * [OPTIONS] [PROMPT]} with session isolation and dual-layer timeouts.
     *
     * @param runtimeContext Per-call AgentScope runtime context (injected automatically, not an LLM
     *     parameter)
     * @param prompt The task description or prompt to send to Claude Code CLI
     * @param cliPath Optional executable path for claude (defaults to 'claude')
     * @param model Optional model name or alias override (passed via {@code --model})
     * @param effort Optional effort level for the current session (passed via {@code --effort}:
     *     low|medium|high|xhigh|max)
     * @param permissionMode Optional permission mode (passed via {@code --permission-mode})
     * @param timeoutSeconds Optional hard wall-clock execution timeout in seconds (inherits {@link
     *     AgentConfiguration#effectiveTaskExecutionTimeoutSeconds()} when omitted)
     * @param idleTimeoutSeconds Optional inactivity heartbeat timeout in seconds (defaults to 180)
     * @param extraArgs Optional additional command-line arguments to pass to the claude binary
     * @param continueLastSession Explicitly continue the external most recent conversation ({@code
     *     -c}); defaults to {@code false} for strict session isolation
     * @param conversation Optional previous Claude Code session ID or name to pass via {@code
     *     --resume}
     * @param newSession Set {@code true} to force a brand-new isolated Claude Code session even if
     *     the current Emailclaw session already has a cached {@code session_id}
     * @return Structured {@link ToolResultBlock} containing output text, execution state, and
     *     metadata
     */
    @Tool(
            name = "invokeClaudeCodeCli",
            description =
                    "Invoke Claude Code CLI using 'claude -p --output-format stream-json --verbose"
                            + " [OPTIONS] [PROMPT]' to execute coding tasks, analyze code, explain"
                            + " files, or apply project modifications non-interactively, returning"
                            + " structured JSON results (including session_id for resumption)."
                            + " Supports optional --model and --effort (low|medium|high|xhigh|max),"
                            + " dual-layer timeouts (idle_timeout_seconds inactivity watchdog +"
                            + " timeout_seconds hard wall-clock limit), and strict per-session"
                            + " isolation. Session selection rules: (1) On the first call in a new"
                            + " Emailclaw project or session without a historical claude"
                            + " session_id, start a brand-new isolated session (do NOT pass -c,"
                            + " --continue, -r, or --resume). (2) Within the same Emailclaw"
                            + " session, if a session_id exists in history (or was cached from a"
                            + " prior turn or timed-out run), resume it via conversation (--resume"
                            + " <ID>). (3) Pass continue_last_session=true (-c) ONLY when the user"
                            + " explicitly requests -c. (4) Set new_session=true to force a fresh"
                            + " session.")
    public ToolResultBlock invokeClaudeCodeCli(
            RuntimeContext runtimeContext,
            @ToolParam(
                            name = "prompt",
                            description =
                                    "The task description or prompt to send to Claude Code CLI.")
                    String prompt,
            @ToolParam(
                            name = "cli_path",
                            description =
                                    "Optional executable path for claude. If omitted, defaults to"
                                            + " 'claude'.",
                            required = false)
                    String cliPath,
            @ToolParam(
                            name = "model",
                            description =
                                    "Optional model for the current Claude Code session to pass via"
                                        + " --model (e.g. 'sonnet', 'opus', 'haiku', 'fable', or a"
                                        + " full model name). Omit or leave empty to use the Claude"
                                        + " Code default model.",
                            required = false)
                    String model,
            @ToolParam(
                            name = "effort",
                            description =
                                    "Optional effort level for the current Claude Code session to"
                                            + " pass via --effort (low|medium|high|xhigh|max). Omit"
                                            + " or leave empty to use the Claude Code default"
                                            + " effort.",
                            required = false)
                    String effort,
            @ToolParam(
                            name = "permission_mode",
                            description =
                                    "Optional permission mode (e.g. 'bypassPermissions', 'auto',"
                                            + " 'plan', 'acceptEdits', 'dontAsk', 'manual').",
                            required = false)
                    String permissionMode,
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
                                    "Optional inactivity timeout in seconds with zero stream-json"
                                            + " activity events before terminating a stalled"
                                            + " process (default 180s).",
                            required = false)
                    Integer idleTimeoutSeconds,
            @ToolParam(
                            name = "extra_args",
                            description =
                                    "Optional additional command-line arguments to pass to the"
                                            + " claude binary. Do not include -c, --continue, -r,"
                                            + " or --resume unless explicitly requested by the"
                                            + " user.",
                            required = false)
                    String extraArgs,
            @ToolParam(
                            name = "continue_last_session",
                            description =
                                    "Whether to pass -c/--continue to resume the most recent"
                                            + " external Claude Code conversation in the directory."
                                            + " Defaults to false for strict project/session"
                                            + " isolation. Set true ONLY when the user explicitly"
                                            + " requests -c.",
                            required = false)
                    Boolean continueLastSession,
            @ToolParam(
                            name = "conversation",
                            description =
                                    "Optional previous Claude Code session_id from the current"
                                            + " Emailclaw session to resume via --resume. Takes"
                                            + " precedence over -c/--continue. Omit to start a"
                                            + " fresh isolated session (or auto-resume cached"
                                            + " session ID).",
                            required = false)
                    String conversation,
            @ToolParam(
                            name = "new_session",
                            description =
                                    "Set true to explicitly force a brand-new isolated Claude Code"
                                            + " session even if this Emailclaw session already has"
                                            + " a cached session_id (default false).",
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
                        "Resuming cached Claude Code CLI session_id={0} for Emailclaw session"
                                + " scope={1}",
                        new Object[] {cachedConversationId, sessionScopeKey});
            } else {
                sessionModeLabel = "isolated_new_session";
            }
        }

        LOGGER.log(
                Level.INFO,
                "InvokeClaudeCodeCli tool call initiated: promptLength={0}, model={1}, effort={2},"
                        + " permissionMode={3}, sessionMode={4}, continueLastSession={5},"
                        + " conversation={6}, scopeKey={7}",
                new Object[] {
                    prompt != null ? prompt.length() : 0,
                    normalizedModel,
                    normalizedEffort,
                    permissionMode,
                    sessionModeLabel,
                    effectiveContinue,
                    effectiveConversation,
                    sessionScopeKey
                });

        if (prompt == null || prompt.isBlank()) {
            LOGGER.warning("InvokeClaudeCodeCli tool call rejected: prompt is empty");
            return ToolResultBlock.builder()
                    .output(
                            TextBlock.builder()
                                    .text(
                                            ClaudeCodeJsonUtils.createErrorJson(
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
                            + "'. Allowed values are: low, medium, high, xhigh, max.";
            LOGGER.log(Level.WARNING, "InvokeClaudeCodeCli tool call rejected: {0}", errorMsg);
            return ToolResultBlock.builder()
                    .output(
                            TextBlock.builder()
                                    .text(ClaudeCodeJsonUtils.createErrorJson(errorMsg, -1))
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
                "Launching Claude Code CLI tool execution: cliPath={0}, workingDir={1},"
                        + " hardTimeout={2}s, idleTimeout={3}s, model={4}, effort={5},"
                        + " permissionMode={6}, continueLastSession={7}, conversation={8}",
                new Object[] {
                    actualCliPath,
                    targetWorkingDir,
                    effectiveHardTimeout,
                    effectiveIdleTimeout,
                    normalizedModel,
                    normalizedEffort,
                    permissionMode,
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

        ClaudeCodeExecutionRequest request =
                new ClaudeCodeExecutionRequest(
                        actualCliPath,
                        prompt,
                        targetWorkingDir,
                        normalizedModel,
                        normalizedEffort,
                        permissionMode,
                        effectiveHardTimeout,
                        effectiveIdleTimeout,
                        extraArgs,
                        effectiveContinue,
                        effectiveConversation,
                        onConversationIdDiscovered);

        ClaudeCodeExecutionResult result = processRunner.execute(request);

        String capturedConversationId =
                resolveCapturedConversationId(result, effectiveConversation);
        if (sessionScopeKey != null && capturedConversationId != null) {
            sessionCache.put(sessionScopeKey, capturedConversationId);
        }

        LOGGER.log(
                Level.INFO,
                "Claude Code CLI tool execution completed: success={0}, exitCode={1}, timedOut={2},"
                        + " timeoutReason={3}, sessionId={4}",
                new Object[] {
                    result.success(),
                    result.exitCode(),
                    result.timedOut(),
                    result.timeoutReason(),
                    capturedConversationId
                });

        if (result.timedOut()) {
            ClaudeCodeTimeoutReason timeoutReason =
                    result.timeoutReason() != null
                            ? result.timeoutReason()
                            : ClaudeCodeTimeoutReason.HARD_TIMEOUT;
            String timeoutMessage =
                    result.error() != null && !result.error().isBlank()
                            ? result.error()
                            : "Claude Code CLI execution timed out after "
                                    + effectiveHardTimeout
                                    + " seconds.";
            String partialResponseTail =
                    result.streamSummary() != null
                            ? result.streamSummary().accumulatedText()
                            : null;
            String timeoutJson =
                    ClaudeCodeJsonUtils.createTimeoutJson(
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
                            : "Claude Code CLI execution failed with exit code "
                                    + result.exitCode();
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
                                            ClaudeCodeJsonUtils.createErrorJson(
                                                    error,
                                                    result.exitCode(),
                                                    capturedConversationId,
                                                    result.lastStageSummary()))
                                    .build())
                    .state(ToolResultState.ERROR)
                    .metadata(Map.copyOf(metadata))
                    .build();
        }

        String structuredPayload = resolveSuccessPayload(result);
        if (capturedConversationId != null) {
            LOGGER.log(
                    Level.INFO, "Claude Code CLI returned session ID: {0}", capturedConversationId);
        }

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("exitCode", result.exitCode());
        metadata.put("timedOut", false);
        metadata.put("timeoutReason", ClaudeCodeTimeoutReason.NONE.name());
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
                .output(TextBlock.builder().text(structuredPayload).build())
                .state(ToolResultState.SUCCESS)
                .metadata(Map.copyOf(metadata))
                .build();
    }

    /**
     * Backward-compatible Java convenience overload without {@link RuntimeContext}, {@code
     * idleTimeoutSeconds}, or {@code newSession}.
     */
    public ToolResultBlock invokeClaudeCodeCli(
            String prompt,
            String cliPath,
            String model,
            String effort,
            String permissionMode,
            Integer timeoutSeconds,
            String extraArgs,
            Boolean continueLastSession,
            String conversation) {
        return invokeClaudeCodeCli(
                null,
                prompt,
                cliPath,
                model,
                effort,
                permissionMode,
                timeoutSeconds,
                null,
                extraArgs,
                continueLastSession,
                conversation,
                null);
    }

    private String resolveSuccessPayload(ClaudeCodeExecutionResult result) {
        if (result.streamSummary() != null
                && result.streamSummary().finalResultJson() != null
                && !result.streamSummary().finalResultJson().isBlank()) {
            return result.streamSummary().finalResultJson();
        }
        return ClaudeCodeJsonUtils.extractCleanJson(result.stdout());
    }

    private String resolveCapturedConversationId(
            ClaudeCodeExecutionResult result, String fallbackConversation) {
        if (result.conversationId() != null && !result.conversationId().isBlank()) {
            return result.conversationId().trim();
        }
        String fromStdout = ClaudeCodeJsonUtils.extractConversationId(result.stdout());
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
