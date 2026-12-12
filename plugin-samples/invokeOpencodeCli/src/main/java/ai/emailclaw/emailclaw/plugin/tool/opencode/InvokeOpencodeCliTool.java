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

import ai.emailclaw.emailclaw.model.AgentConfiguration;
import ai.emailclaw.emailclaw.model.AgentInfo;
import ai.emailclaw.emailclaw.model.ProjectInfo;
import ai.emailclaw.emailclaw.plugin.PluginContext;
import ai.emailclaw.emailclaw.service.ToolRuntimeContext;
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
import java.util.Map;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Execution tool for OpenCode CLI.
 *
 * <p>Exposes the {@code invokeOpencodeCli} tool to AgentScope Java agents with strict project and
 * Emailclaw session isolation, {@code --format json} streaming NDJSON heartbeat parsing,
 * dual-layer timeouts (idle vs. hard wall-clock ceiling), and immediate {@code sessionID} capture
 * for seamless continuation across interrupted or multi-turn workflows.
 */
public class InvokeOpencodeCliTool {

    private static final Logger LOGGER = Logger.getLogger(InvokeOpencodeCliTool.class.getName());

    public static final String DEFAULT_CLI_PATH = "opencode";
    public static final int DEFAULT_TIMEOUT_SECONDS = 1800;
    public static final int DEFAULT_IDLE_TIMEOUT_SECONDS =
            DefaultOpencodeProcessRunner.DEFAULT_IDLE_TIMEOUT_SECONDS;

    private volatile PluginContext context;
    private final OpencodeProcessRunner processRunner;
    private final String defaultCliPath;
    private final int defaultTimeoutSeconds;
    private final int defaultIdleTimeoutSeconds;
    private final OpencodeSessionCache sessionCache;

    /**
     * Constructs the tool with the framework plugin context, default process runner, and standard
     * industrial-grade timeout/session settings.
     *
     * @param context Framework plugin context
     */
    public InvokeOpencodeCliTool(PluginContext context) {
        this(
                context,
                new DefaultOpencodeProcessRunner(),
                DEFAULT_CLI_PATH,
                DEFAULT_TIMEOUT_SECONDS,
                DEFAULT_IDLE_TIMEOUT_SECONDS,
                new OpencodeSessionCache());
    }

    /**
     * Dependency-injected constructor with custom path resolver adhering to Pure DI.
     *
     * @param context Framework plugin context
     * @param pathResolver Strategy for locating OpenCode CLI executable
     */
    public InvokeOpencodeCliTool(PluginContext context, OpencodePathResolver pathResolver) {
        this(
                context,
                new DefaultOpencodeProcessRunner(pathResolver),
                DEFAULT_CLI_PATH,
                DEFAULT_TIMEOUT_SECONDS,
                DEFAULT_IDLE_TIMEOUT_SECONDS,
                new OpencodeSessionCache());
    }

    /**
     * 4-argument Pure DI constructor preserved for backward compatibility.
     *
     * @param context Framework plugin context
     * @param processRunner Strategy runner for executing the CLI process
     * @param defaultCliPath Default executable binary path (defaults to 'opencode')
     * @param defaultTimeoutSeconds Default hard timeout in seconds
     */
    public InvokeOpencodeCliTool(
            PluginContext context,
            OpencodeProcessRunner processRunner,
            String defaultCliPath,
            int defaultTimeoutSeconds) {
        this(
                context,
                processRunner,
                defaultCliPath,
                defaultTimeoutSeconds,
                DEFAULT_IDLE_TIMEOUT_SECONDS,
                new OpencodeSessionCache());
    }

    /**
     * Full dependency-injected constructor adhering to the Pure DI pattern.
     *
     * @param context Framework plugin context
     * @param processRunner Strategy runner for executing the CLI process
     * @param defaultCliPath Default executable binary path (defaults to 'opencode')
     * @param defaultTimeoutSeconds Default hard timeout in seconds (defaults to 1800)
     * @param defaultIdleTimeoutSeconds Default idle inactivity timeout in seconds (defaults to 180)
     * @param sessionCache Bounded per-(project, session) cache storing discovered OpenCode
     *     {@code sessionID}s
     */
    public InvokeOpencodeCliTool(
            PluginContext context,
            OpencodeProcessRunner processRunner,
            String defaultCliPath,
            int defaultTimeoutSeconds,
            int defaultIdleTimeoutSeconds,
            OpencodeSessionCache sessionCache) {
        this.context = context;
        this.processRunner =
                processRunner != null ? processRunner : new DefaultOpencodeProcessRunner();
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
        this.sessionCache = sessionCache != null ? sessionCache : new OpencodeSessionCache();
        LOGGER.fine("InvokeOpencodeCliTool initialized");
    }

    /**
     * Returns the internal session cache storing Emailclaw session-to-OpenCode {@code sessionID}
     * mappings.
     *
     * @return Active {@link OpencodeSessionCache} instance
     */
    OpencodeSessionCache getSessionCache() {
        return sessionCache;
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
     * Executes the OpenCode CLI using {@code opencode run [message..]} with strict session isolation
     * and dual-layer timeout monitoring, returning a structured {@link ToolResultBlock}.
     *
     * @param runtimeContext Framework-injected runtime context carrying session ID and agent config
     * @param prompt The task description or prompt to send to OpenCode CLI
     * @param cliPath Optional executable path for opencode (defaults to 'opencode')
     * @param model Optional model name override (passed via {@code -m})
     * @param effort Optional provider-specific reasoning effort variant (passed via {@code
     *     --variant})
     * @param timeoutSeconds Optional hard wall-clock execution timeout in seconds (defaults to
     *     active agent configuration or 1800s)
     * @param idleTimeoutSeconds Optional inactivity timeout in seconds with zero stream events
     *     before terminating a stalled process (defaults to 180s)
     * @param extraArgs Optional additional command-line arguments to pass to the opencode binary
     * @param continueLastSession Whether to pass {@code --continue} to resume the globally most
     *     recent OpenCode session (defaults to false for strict isolation)
     * @param conversation Optional explicit OpenCode {@code sessionID} passed via {@code
     *     --session}
     * @param newSession Set true to force a brand-new isolated session bypassing cached auto-resume
     * @return Structured {@link ToolResultBlock} containing output text, execution state, and
     *     metadata
     */
    @Tool(
            name = "invokeOpencodeCli",
            description =
                    "Invoke OpenCode CLI using 'opencode run --format json [message..]' to"
                            + " execute coding tasks, analyze code, explain files, or apply project"
                            + " modifications with per-session isolation and streaming activity"
                            + " heartbeats, returning structured JSON results.")
    public ToolResultBlock invokeOpencodeCli(
            RuntimeContext runtimeContext,
            @ToolParam(
                            name = "prompt",
                            description = "The task description or prompt to send to OpenCode CLI.")
                    String prompt,
            @ToolParam(
                            name = "cli_path",
                            description =
                                    "Optional executable path for opencode. If omitted, defaults to"
                                            + " 'opencode'.",
                            required = false)
                    String cliPath,
            @ToolParam(
                            name = "model",
                            description =
                                    "Optional model name or override to pass to OpenCode CLI via"
                                            + " -m/--model (e.g. 'openai/gpt-4o',"
                                            + " 'anthropic/claude-3-5-sonnet').",
                            required = false)
                    String model,
            @ToolParam(
                            name = "effort",
                            description =
                                    "Optional model variant / reasoning effort passed via"
                                            + " --variant (e.g. 'high', 'max', 'minimal').",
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
                                    "Optional inactivity timeout in seconds with zero stream"
                                            + " activity events before terminating a stalled"
                                            + " process (default 180s).",
                            required = false)
                    Integer idleTimeoutSeconds,
            @ToolParam(
                            name = "extra_args",
                            description =
                                    "Optional additional command-line arguments to pass to the"
                                            + " opencode binary. Do not include -c/--continue"
                                            + " unless explicitly requested by the user.",
                            required = false)
                    String extraArgs,
            @ToolParam(
                            name = "continue_last_session",
                            description =
                                    "Whether to pass '--continue' to resume the globally most"
                                            + " recent external OpenCode session. Defaults to"
                                            + " false for strict project/session isolation. Set"
                                            + " true ONLY when the user explicitly asks for"
                                            + " --continue/-c.",
                            required = false)
                    Boolean continueLastSession,
            @ToolParam(
                            name = "conversation",
                            description =
                                    "Optional previous OpenCode sessionID from the current"
                                            + " Emailclaw session to resume via '--session <id>'."
                                            + " Omit to start a fresh isolated session (or"
                                            + " auto-resume the current session's cached"
                                            + " sessionID).",
                            required = false)
                    String conversation,
            @ToolParam(
                            name = "new_session",
                            description =
                                    "Set true to explicitly force a brand-new isolated OpenCode"
                                            + " session even if this Emailclaw session already has"
                                            + " a cached sessionID (default false).",
                            required = false)
                    Boolean newSession) {
        String normalizedModel = (model != null && !model.isBlank()) ? model.trim() : null;
        String normalizedEffort = (effort != null && !effort.isBlank()) ? effort.trim() : null;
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
        } else if (Boolean.TRUE.equals(continueLastSession) || hasContinueFlag(extraArgs)) {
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
                        "Resuming cached OpenCode CLI sessionID={0} for Emailclaw session"
                                + " scope={1}",
                        new Object[] {cachedConversationId, sessionScopeKey});
            } else {
                sessionModeLabel = "isolated_new_session";
            }
        }

        LOGGER.log(
                Level.INFO,
                "InvokeOpencodeCli tool call initiated: promptLength={0}, model={1}, effort={2},"
                        + " sessionMode={3}, continueLastSession={4}, conversation={5},"
                        + " scopeKey={6}",
                new Object[] {
                    prompt != null ? prompt.length() : 0,
                    normalizedModel,
                    normalizedEffort,
                    sessionModeLabel,
                    effectiveContinue,
                    effectiveConversation,
                    sessionScopeKey
                });

        if (prompt == null || prompt.isBlank()) {
            LOGGER.warning("InvokeOpencodeCli tool call rejected: prompt is empty");
            return ToolResultBlock.builder()
                    .output(
                            TextBlock.builder()
                                    .text(
                                            OpencodeJsonUtils.createErrorJson(
                                                    "Prompt cannot be empty or blank.", -1))
                                    .build())
                    .state(ToolResultState.ERROR)
                    .metadata(Map.of("exitCode", -1, "error", "Prompt cannot be empty or blank."))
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
                "Launching OpenCode CLI tool execution: cliPath={0}, workingDir={1},"
                        + " hardTimeout={2}s, idleTimeout={3}s, model={4}, effort={5},"
                        + " continueLastSession={6}, conversation={7}",
                new Object[] {
                    actualCliPath,
                    targetWorkingDir,
                    effectiveHardTimeout,
                    effectiveIdleTimeout,
                    normalizedModel,
                    normalizedEffort,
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

        OpencodeExecutionRequest request =
                new OpencodeExecutionRequest(
                        actualCliPath,
                        prompt,
                        targetWorkingDir,
                        normalizedModel,
                        normalizedEffort,
                        effectiveHardTimeout,
                        effectiveIdleTimeout,
                        extraArgs,
                        effectiveContinue,
                        effectiveConversation,
                        onConversationIdDiscovered);

        OpencodeExecutionResult result = processRunner.execute(request);

        String capturedConversationId =
                resolveCapturedConversationId(result, effectiveConversation);
        if (sessionScopeKey != null && capturedConversationId != null) {
            sessionCache.put(sessionScopeKey, capturedConversationId);
        }

        LOGGER.log(
                Level.INFO,
                "OpenCode CLI tool execution completed: success={0}, exitCode={1}, timedOut={2},"
                        + " timeoutReason={3}, conversationId={4}",
                new Object[] {
                    result.success(),
                    result.exitCode(),
                    result.timedOut(),
                    result.timeoutReason(),
                    capturedConversationId
                });

        if (result.timedOut()) {
            OpencodeTimeoutReason timeoutReason =
                    result.timeoutReason() != null
                            ? result.timeoutReason()
                            : OpencodeTimeoutReason.HARD_TIMEOUT;
            String timeoutMessage =
                    result.error() != null && !result.error().isBlank()
                            ? result.error()
                            : "OpenCode CLI execution timed out after "
                                    + effectiveHardTimeout
                                    + " seconds.";
            String partialResponseTail =
                    result.streamSummary() != null
                            ? result.streamSummary().accumulatedText()
                            : null;
            String timeoutJson =
                    OpencodeJsonUtils.createTimeoutJson(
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
                            : "OpenCode CLI execution failed with exit code " + result.exitCode();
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
                                            OpencodeJsonUtils.createErrorJson(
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
            LOGGER.log(Level.INFO, "OpenCode CLI returned sessionID: {0}", capturedConversationId);
        }

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("exitCode", result.exitCode());
        metadata.put("timedOut", false);
        metadata.put("timeoutReason", OpencodeTimeoutReason.NONE.name());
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
     * Backward-compatible 6-argument Java convenience overload without {@link RuntimeContext},
     * {@code effort}, {@code idleTimeoutSeconds}, {@code conversation}, or {@code newSession}.
     */
    public ToolResultBlock invokeOpencodeCli(
            String prompt,
            String cliPath,
            String model,
            Integer timeoutSeconds,
            String extraArgs,
            Boolean continueLastSession) {
        return invokeOpencodeCli(
                null,
                prompt,
                cliPath,
                model,
                null,
                timeoutSeconds,
                null,
                extraArgs,
                continueLastSession,
                null,
                null);
    }

    private String resolveSuccessPayload(OpencodeExecutionResult result) {
        String clean = OpencodeJsonUtils.extractCleanJson(result.stdout());
        if (!"{}".equals(clean)) {
            return clean;
        }
        if (result.streamSummary() != null
                && result.streamSummary().finalResponse() != null
                && !result.streamSummary().finalResponse().isBlank()) {
            String fromStreamText =
                    OpencodeJsonUtils.extractCleanJson(result.streamSummary().finalResponse());
            if (!"{}".equals(fromStreamText)) {
                return fromStreamText;
            }
        }
        if (result.streamSummary() != null
                && result.streamSummary().finalResultJson() != null
                && !result.streamSummary().finalResultJson().isBlank()) {
            return result.streamSummary().finalResultJson();
        }
        return clean;
    }

    private String resolveCapturedConversationId(
            OpencodeExecutionResult result, String fallbackConversation) {
        if (result.conversationId() != null && !result.conversationId().isBlank()) {
            return result.conversationId().trim();
        }
        String fromStdout = OpencodeJsonUtils.extractConversationId(result.stdout());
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
     *
     * <p>Adheres strictly to the architectural invariant that projects obtained from {@link
     * ai.emailclaw.emailclaw.service.ProjectService} and {@link ToolRuntimeContext#currentProject()}
     * are non-null.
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
            ProjectInfo activeProject = context.chatService().toolRuntimeContext().currentProject();
            Path resolved = resolveDirectoryIfExists(activeProject.getBaseDirectory());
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

    private boolean hasContinueFlag(String extraArgs) {
        if (extraArgs == null || extraArgs.isBlank()) {
            return false;
        }
        for (String token : extraArgs.trim().split("\\s+")) {
            if ("-c".equals(token) || "--continue".equals(token)) {
                return true;
            }
        }
        return false;
    }

    private Path resolveDirectoryIfExists(String directoryPath) {
        if (directoryPath == null || directoryPath.isBlank()) {
            return null;
        }
        Path projectDir = Paths.get(directoryPath).toAbsolutePath().normalize();
        return (Files.exists(projectDir) && Files.isDirectory(projectDir)) ? projectDir : null;
    }
}
