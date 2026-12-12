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
 * Execution tool for Google Antigravity CLI.
 *
 * <p>Exposes the {@code invokeAntigravityCli} tool to AgentScope Java agents, allowing autonomous
 * agents to invoke the Antigravity CLI in non-interactive headless print mode ({@code -p}/{@code
 * --print} {@code --output-format stream-json}) with strict per-session/per-project isolation,
 * live {@code conversation_id} discovery caching, and dual-layer timeouts (inactivity heartbeat
 * watchdog + wall-clock hard limit aligned with {@link
 * AgentConfiguration#effectiveTaskExecutionTimeoutSeconds()}).
 */
public class InvokeAntigravityCliTool {

    private static final Logger LOGGER = Logger.getLogger(InvokeAntigravityCliTool.class.getName());

    public static final String DEFAULT_CLI_PATH = "agy";
    public static final int DEFAULT_TIMEOUT_SECONDS = 1800;
    public static final int DEFAULT_IDLE_TIMEOUT_SECONDS = 180;
    public static final Set<String> ALLOWED_EFFORTS =
            Set.of("low", "medium", "high", "xhigh", "max");

    private volatile PluginContext context;
    private final AntigravityProcessRunner processRunner;
    private final String defaultCliPath;
    private final int defaultTimeoutSeconds;
    private final int defaultIdleTimeoutSeconds;
    private final boolean defaultDangerouslySkipPermissions;
    private final AntigravitySessionCache sessionCache;

    /**
     * Constructs the tool with the framework plugin context, default process runner, and standard
     * settings.
     *
     * @param context Framework plugin context
     */
    public InvokeAntigravityCliTool(PluginContext context) {
        this(
                context,
                new DefaultAntigravityProcessRunner(),
                DEFAULT_CLI_PATH,
                DEFAULT_TIMEOUT_SECONDS,
                DEFAULT_IDLE_TIMEOUT_SECONDS,
                true,
                new AntigravitySessionCache());
    }

    /**
     * Dependency-injected constructor with custom path resolver adhering to Pure DI.
     *
     * @param context Framework plugin context
     * @param pathResolver Strategy for locating Antigravity CLI executable
     */
    public InvokeAntigravityCliTool(PluginContext context, AntigravityPathResolver pathResolver) {
        this(
                context,
                new DefaultAntigravityProcessRunner(pathResolver),
                DEFAULT_CLI_PATH,
                DEFAULT_TIMEOUT_SECONDS,
                DEFAULT_IDLE_TIMEOUT_SECONDS,
                true,
                new AntigravitySessionCache());
    }

    /**
     * Backward-compatible dependency-injected constructor adhering to the Pure DI pattern.
     *
     * @param context Framework plugin context
     * @param processRunner Strategy runner for executing the CLI process
     * @param defaultCliPath Default executable binary path (defaults to 'agy')
     * @param defaultTimeoutSeconds Default hard wall-clock timeout in seconds (defaults to 1800)
     * @param defaultDangerouslySkipPermissions Whether to skip permission confirmation by default
     */
    public InvokeAntigravityCliTool(
            PluginContext context,
            AntigravityProcessRunner processRunner,
            String defaultCliPath,
            int defaultTimeoutSeconds,
            boolean defaultDangerouslySkipPermissions) {
        this(
                context,
                processRunner,
                defaultCliPath,
                defaultTimeoutSeconds,
                DEFAULT_IDLE_TIMEOUT_SECONDS,
                defaultDangerouslySkipPermissions,
                new AntigravitySessionCache());
    }

    /**
     * Full dependency-injected constructor adhering to the Pure DI pattern.
     *
     * @param context Framework plugin context
     * @param processRunner Strategy runner for executing the CLI process
     * @param defaultCliPath Default executable binary path (defaults to 'agy')
     * @param defaultTimeoutSeconds Default hard wall-clock timeout in seconds (defaults to 1800)
     * @param defaultIdleTimeoutSeconds Default inactivity heartbeat timeout in seconds (defaults
     *     to 180)
     * @param defaultDangerouslySkipPermissions Whether to skip permission confirmation by default
     * @param sessionCache Pure DI session cache mapping {@code projectId::sessionId} to {@code
     *     agy} {@code conversation_id}
     */
    public InvokeAntigravityCliTool(
            PluginContext context,
            AntigravityProcessRunner processRunner,
            String defaultCliPath,
            int defaultTimeoutSeconds,
            int defaultIdleTimeoutSeconds,
            boolean defaultDangerouslySkipPermissions,
            AntigravitySessionCache sessionCache) {
        this.context = context;
        this.processRunner =
                processRunner != null ? processRunner : new DefaultAntigravityProcessRunner();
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
        this.defaultDangerouslySkipPermissions = defaultDangerouslySkipPermissions;
        this.sessionCache = sessionCache != null ? sessionCache : new AntigravitySessionCache();
        LOGGER.fine("InvokeAntigravityCliTool initialized");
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
     * Executes the Google Antigravity CLI in headless stream-json print mode with session
     * isolation and dual-layer timeouts.
     *
     * @param runtimeContext Per-call AgentScope runtime context (injected automatically, not an LLM
     *     parameter)
     * @param prompt The task description or prompt to send to Antigravity CLI
     * @param cliPath Optional path to the agy executable
     * @param workingDirectory Optional working directory where the CLI should execute
     * @param model Optional model for the current CLI session ({@code --model})
     * @param effort Optional reasoning effort for the current CLI session ({@code --effort}:
     *     low|medium|high|xhigh|max)
     * @param timeoutSeconds Optional hard wall-clock timeout in seconds (inherits {@link
     *     AgentConfiguration#effectiveTaskExecutionTimeoutSeconds()} when omitted)
     * @param idleTimeoutSeconds Optional inactivity heartbeat timeout in seconds (defaults to 180)
     * @param dangerouslySkipPermissions Whether to automatically pass --dangerously-skip-permissions
     * @param extraArgs Optional additional command-line arguments to pass to the agy binary
     * @param continueLastSession Explicitly continue the external most recent conversation ({@code
     *     -c}); defaults to {@code false} for strict session isolation
     * @param conversation Optional previous agy session/conversation ID to pass via {@code
     *     --conversation}
     * @param newSession Set {@code true} to force a brand-new isolated agy session even if the
     *     current Emailclaw session already has a cached {@code conversation_id}
     * @return Structured {@link ToolResultBlock} containing output text, execution state, and
     *     metadata
     */
    @Tool(
            name = "invokeAntigravityCli",
            description =
                    "Invoke Google Antigravity CLI (agy) in headless print mode (-p/--print"
                        + " --output-format stream-json) to execute tasks, run tests, analyze code,"
                        + " or generate artifacts, returning structured JSON results (including"
                        + " conversation_id for resumption). Supports optional --model and --effort"
                        + " (low|medium|high|xhigh|max), dual-layer timeouts (idle_timeout_seconds"
                        + " inactivity watchdog + timeout_seconds hard wall-clock limit), and"
                        + " strict per-session isolation. Session selection rules: (1) On the first"
                        + " call in a new Emailclaw project or session without a historical agy"
                        + " conversation_id, start a brand-new isolated session (do NOT pass"
                        + " -c/--continue). (2) Within the same Emailclaw session, if an agy"
                        + " conversation_id exists in history (or was cached from a prior turn or"
                        + " timed-out run), resume it via conversation (--conversation <ID>). (3)"
                        + " Pass continue_last_session=true (-c) ONLY when the user explicitly asks"
                        + " to continue an external CLI session with -c. (4) Set new_session=true"
                        + " to force a fresh session.")
    public ToolResultBlock invokeAntigravityCli(
            RuntimeContext runtimeContext,
            @ToolParam(
                            name = "prompt",
                            description =
                                    "The task description or prompt to send to Antigravity CLI.")
                    String prompt,
            @ToolParam(
                            name = "cli_path",
                            description =
                                    "Optional absolute path to the agy executable. If omitted,"
                                            + " uses the default 'agy'.",
                            required = false)
                    String cliPath,
            @ToolParam(
                            name = "working_directory",
                            description =
                                    "Optional working directory where the CLI should execute. If"
                                            + " omitted, the current workspace/project directory is"
                                            + " used.",
                            required = false)
                    String workingDirectory,
            @ToolParam(
                            name = "model",
                            description =
                                    "Optional model for the current CLI session to pass via --model"
                                            + " (e.g. 'gemini-2.5-pro'). Omit or leave empty to use"
                                            + " the agy default model.",
                            required = false)
                    String model,
            @ToolParam(
                            name = "effort",
                            description =
                                    "Optional reasoning effort for the current CLI session to pass"
                                            + " via --effort (low|medium|high|xhigh|max). Omit or"
                                            + " leave empty to use the agy default effort.",
                            required = false)
                    String effort,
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
                            name = "dangerously_skip_permissions",
                            description =
                                    "Whether to automatically pass --dangerously-skip-permissions"
                                            + " for non-interactive execution (default is true).",
                            required = false)
                    Boolean dangerouslySkipPermissions,
            @ToolParam(
                            name = "extra_args",
                            description =
                                    "Optional additional command-line arguments to pass to the agy"
                                            + " binary. Do not include -c or --continue unless"
                                            + " explicitly requested by the user.",
                            required = false)
                    String extraArgs,
            @ToolParam(
                            name = "continue_last_session",
                            description =
                                    "Whether to pass -c/--continue to resume the globally most"
                                            + " recent external agy conversation. Defaults to false"
                                            + " for strict project/session isolation. Set true"
                                            + " ONLY when the user explicitly requests -c.",
                            required = false)
                    Boolean continueLastSession,
            @ToolParam(
                            name = "conversation",
                            description =
                                    "Optional previous agy conversation_id from the current"
                                            + " Emailclaw session to resume via --conversation."
                                            + " Takes precedence over -c/--continue. Omit to start"
                                            + " a fresh isolated session (or auto-resume cached"
                                            + " session ID).",
                            required = false)
                    String conversation,
            @ToolParam(
                            name = "new_session",
                            description =
                                    "Set true to explicitly force a brand-new isolated agy session"
                                            + " even if this Emailclaw session already has a"
                                            + " cached conversation_id (default false).",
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
                        "Resuming cached Antigravity CLI conversation_id={0} for Emailclaw"
                                + " session scope={1}",
                        new Object[] {cachedConversationId, sessionScopeKey});
            } else {
                sessionModeLabel = "isolated_new_session";
            }
        }

        LOGGER.log(
                Level.INFO,
                "InvokeAntigravityCli tool call initiated: promptLength={0}, workingDir={1},"
                        + " model={2}, effort={3}, sessionMode={4}, continueLastSession={5},"
                        + " conversation={6}, scopeKey={7}",
                new Object[] {
                    prompt != null ? prompt.length() : 0,
                    workingDirectory,
                    normalizedModel,
                    normalizedEffort,
                    sessionModeLabel,
                    effectiveContinue,
                    effectiveConversation,
                    sessionScopeKey
                });

        if (prompt == null || prompt.isBlank()) {
            LOGGER.warning("InvokeAntigravityCli tool call rejected: prompt is empty");
            return ToolResultBlock.builder()
                    .output(
                            TextBlock.builder()
                                    .text(
                                            AntigravityJsonUtils.createErrorJson(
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
            LOGGER.log(Level.WARNING, "InvokeAntigravityCli tool call rejected: {0}", errorMsg);
            return ToolResultBlock.builder()
                    .output(
                            TextBlock.builder()
                                    .text(AntigravityJsonUtils.createErrorJson(errorMsg, -1))
                                    .build())
                    .state(ToolResultState.ERROR)
                    .metadata(Map.of("exitCode", -1, "error", errorMsg))
                    .build();
        }

        Path targetWorkingDir = resolveWorkingDirectory(workingDirectory, runtimeContext);
        int effectiveHardTimeout =
                resolveEffectiveHardTimeoutSeconds(runtimeContext, timeoutSeconds);
        int requestedIdleTimeout =
                (idleTimeoutSeconds != null && idleTimeoutSeconds > 0)
                        ? idleTimeoutSeconds
                        : defaultIdleTimeoutSeconds;
        int effectiveIdleTimeout = Math.min(requestedIdleTimeout, effectiveHardTimeout);
        boolean skipPermissions =
                (dangerouslySkipPermissions != null)
                        ? dangerouslySkipPermissions
                        : defaultDangerouslySkipPermissions;

        LOGGER.log(
                Level.INFO,
                "Launching Antigravity CLI tool execution: workingDir={0}, hardTimeout={1}s,"
                        + " idleTimeout={2}s, model={3}, effort={4}, skipPermissions={5},"
                        + " continueLastSession={6}, conversation={7}",
                new Object[] {
                    targetWorkingDir,
                    effectiveHardTimeout,
                    effectiveIdleTimeout,
                    normalizedModel,
                    normalizedEffort,
                    skipPermissions,
                    effectiveContinue,
                    effectiveConversation
                });

        String actualCliPath = (cliPath != null && !cliPath.isBlank()) ? cliPath : defaultCliPath;
        Consumer<String> onConversationIdDiscovered =
                discoveredId -> {
                    if (sessionScopeKey != null
                            && discoveredId != null
                            && !discoveredId.isBlank()) {
                        sessionCache.put(sessionScopeKey, discoveredId.trim());
                    }
                };

        AntigravityExecutionRequest request =
                new AntigravityExecutionRequest(
                        actualCliPath,
                        prompt,
                        targetWorkingDir,
                        normalizedModel,
                        normalizedEffort,
                        effectiveHardTimeout,
                        effectiveIdleTimeout,
                        skipPermissions,
                        extraArgs,
                        effectiveContinue,
                        effectiveConversation,
                        onConversationIdDiscovered);

        AntigravityExecutionResult result = processRunner.execute(request);

        String capturedConversationId =
                resolveCapturedConversationId(result, effectiveConversation);
        if (sessionScopeKey != null && capturedConversationId != null) {
            sessionCache.put(sessionScopeKey, capturedConversationId);
        }

        LOGGER.log(
                Level.INFO,
                "Antigravity CLI tool execution completed: success={0}, exitCode={1},"
                        + " timedOut={2}, timeoutReason={3}, conversationId={4}",
                new Object[] {
                    result.success(),
                    result.exitCode(),
                    result.timedOut(),
                    result.timeoutReason(),
                    capturedConversationId
                });

        if (result.timedOut()) {
            AntigravityTimeoutReason timeoutReason =
                    result.timeoutReason() != null
                            ? result.timeoutReason()
                            : AntigravityTimeoutReason.HARD_TIMEOUT;
            String timeoutMessage =
                    result.error() != null && !result.error().isBlank()
                            ? result.error()
                            : "Antigravity CLI execution timed out after "
                                    + effectiveHardTimeout
                                    + " seconds.";
            String partialResponseTail =
                    result.streamSummary() != null
                            ? result.streamSummary().accumulatedText()
                            : null;
            String timeoutJson =
                    AntigravityJsonUtils.createTimeoutJson(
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
                            : "Antigravity CLI execution failed with exit code "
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
                                            AntigravityJsonUtils.createErrorJson(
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
                    Level.INFO,
                    "Antigravity CLI returned conversation ID: {0}",
                    capturedConversationId);
        }

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("exitCode", result.exitCode());
        metadata.put("timedOut", false);
        metadata.put("timeoutReason", AntigravityTimeoutReason.NONE.name());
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
    public ToolResultBlock invokeAntigravityCli(
            String prompt,
            String cliPath,
            String workingDirectory,
            String model,
            String effort,
            Integer timeoutSeconds,
            Boolean dangerouslySkipPermissions,
            String extraArgs,
            Boolean continueLastSession,
            String conversation) {
        return invokeAntigravityCli(
                null,
                prompt,
                cliPath,
                workingDirectory,
                model,
                effort,
                timeoutSeconds,
                null,
                dangerouslySkipPermissions,
                extraArgs,
                continueLastSession,
                conversation,
                null);
    }

    private String resolveSuccessPayload(AntigravityExecutionResult result) {
        if (result.streamSummary() != null
                && result.streamSummary().finalResultJson() != null
                && !result.streamSummary().finalResultJson().isBlank()) {
            return result.streamSummary().finalResultJson();
        }
        return AntigravityJsonUtils.extractCleanJson(result.stdout());
    }

    private String resolveCapturedConversationId(
            AntigravityExecutionResult result, String fallbackConversation) {
        if (result.conversationId() != null && !result.conversationId().isBlank()) {
            return result.conversationId().trim();
        }
        String fromStdout = AntigravityJsonUtils.extractConversationId(result.stdout());
        if (fromStdout != null && !fromStdout.isBlank()) {
            return fromStdout.trim();
        }
        if (fallbackConversation != null && !fallbackConversation.isBlank()) {
            return fallbackConversation.trim();
        }
        return null;
    }

    /**
     * Builds the project- and session-scoped key ({@code projectId::sessionId}) used to isolate
     * cached {@code agy} {@code conversation_id} values across Emailclaw projects and sessions.
     */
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

    /**
     * Resolves the effective wall-clock hard timeout by checking explicit tool parameter override
     * first, then {@link AgentConfiguration#effectiveTaskExecutionTimeoutSeconds()}, and finally
     * the plugin default ({@value #DEFAULT_TIMEOUT_SECONDS} seconds).
     */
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
     * Resolves the target working directory for execution.
     *
     * @param pathInput User-specified working directory path or null
     * @param runtimeContext Per-call AgentScope runtime context
     * @return Resolved absolute Path
     */
    private Path resolveWorkingDirectory(String pathInput, RuntimeContext runtimeContext) {
        if (pathInput != null && !pathInput.isBlank()) {
            Path custom = Paths.get(FileNameUtils.expandUserHome(pathInput.trim()));
            if (custom.isAbsolute()) {
                return custom.normalize();
            }
            Path base = getProjectOrWorkspaceBase(runtimeContext);
            return base.resolve(custom).normalize();
        }
        return getProjectOrWorkspaceBase(runtimeContext);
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
