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
package ai.emailclaw.emailclaw.service;

import ai.emailclaw.emailclaw.channel.ChannelIds;
import ai.emailclaw.emailclaw.model.AgentConfiguration;
import ai.emailclaw.emailclaw.model.AgentInfo;
import ai.emailclaw.emailclaw.model.AgentStatRecord;
import ai.emailclaw.emailclaw.model.ChatMessagePart;
import ai.emailclaw.emailclaw.model.ChatMessageRoles;
import ai.emailclaw.emailclaw.model.ChatSessionInfo;
import ai.emailclaw.emailclaw.model.DeliveryMode;
import ai.emailclaw.emailclaw.model.ProjectInfo;
import ai.emailclaw.emailclaw.model.ProviderInfo;
import ai.emailclaw.emailclaw.model.TokenUsageRecord;
import ai.emailclaw.emailclaw.service.memory.DialecticUserModelingService;
import ai.emailclaw.emailclaw.service.memory.MemoAutoSync;
import ai.emailclaw.emailclaw.service.orchestrator.ExecutionModelOverride;
import ai.emailclaw.emailclaw.service.orchestrator.ModelRoutingService;
import ai.emailclaw.emailclaw.service.orchestrator.ResolvedExecutionPlan;
import ai.emailclaw.emailclaw.service.orchestrator.ResolvedExecutionPlan.ResolvedModelSpec;
import ai.emailclaw.emailclaw.service.plan.PlanToHintMiddleware;
import ai.emailclaw.emailclaw.service.security.GovernanceService;
import ai.emailclaw.emailclaw.service.skill.ExperienceReflectionService;
import ai.emailclaw.emailclaw.service.state.CachingAgentStateStore;
import ai.emailclaw.emailclaw.storage.AppContext;
import ai.emailclaw.emailclaw.storage.sqlite.Fts5SearchService;
import io.agentscope.core.agent.AgentRun;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.HintBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.bus.BusEntry;
import io.agentscope.harness.agent.bus.MessageBus;
import io.agentscope.harness.agent.gateway.TurnBusyException;
import io.agentscope.harness.agent.gateway.TurnLease;
import io.agentscope.harness.agent.tool.AgentSpawnTool;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

public class MessagePipeline {

    private static final Logger LOGGER = Logger.getLogger(MessagePipeline.class.getName());

    /**
     * Route key controlling whether prior conversation history of the session is included in
     * reasoning. Absent defaults to {@code true}.
     */
    public static final String ROUTE_KEY_INCLUDE_CHAT_HISTORY = "includeChatHistory";

    /**
     * Optional route key carrying a P1 {@link ExecutionModelOverride} (e.g. from CLI flags or cron
     * overrides).
     */
    public static final String ROUTE_KEY_EXECUTION_OVERRIDE = "executionModelOverride";

    private static final String AGENT_STATE_KEY = "agent_state";

    /**
     * Title generation instruction embedded at the end of the first user message. Moving it to sysPrompt causes LLM to stop outputting [TITLE: xxx].
     * Correct approach: Keep the original call behavior unchanged (instruction still appended to user prompt end, ensuring LLM can see and respond to it), strip it automatically when reading history in partsOf().
     */
    public static final String EMBEDDED_TITLE_INSTRUCTION =
            "\n\n"
                + "---\n"
                + "At the very end of your response, provide a concise session title (at most 12"
                + " words, no quotes, no trailing punctuation, same language as the conversation)"
                + " on its own line in this exact format:\n"
                + "[TITLE: xxx]";

    private final AppContext repository;

    private final AgentService agentService;

    private final ProviderService providerService;

    private final GovernanceService governanceService;

    private final AgentRuntimeDispatcher agentRuntimeDispatcher;

    private final ChatSessionRepository chatSessionRepository;

    private final ChatService chatService;

    private final ToolRuntimeContext toolRuntimeContext;

    private final MessageBusService messageBusService;

    private final MemoAutoSync memoAutoSync;

    private final SessionTitleGenerator titleGenerator;

    private final Fts5SearchService fts5SearchService;

    private final ExperienceReflectionService experienceReflectionService;

    private final DialecticUserModelingService dialecticUserModelingService;

    private final ModelRoutingService modelRoutingService;

    private final Map<String, AgentChatPending> pendingAgentChatReplies = new ConcurrentHashMap<>();

    private final Map<String, AgentRun<AgentEvent>> activeRuns = new ConcurrentHashMap<>();

    private record AgentChatPending(String replyTo, String correlationId) {}

    public MessagePipeline(
            AppContext repository,
            AgentService agentService,
            ProviderService providerService,
            GovernanceService governanceService,
            AgentRuntimeDispatcher agentRuntimeDispatcher,
            ChatSessionRepository chatSessionRepository,
            ToolRuntimeContext toolRuntimeContext,
            MessageBusService messageBusService,
            MemoAutoSync memoAutoSync,
            SessionTitleGenerator titleGenerator,
            ChatService chatService) {
        this(
                repository,
                agentService,
                providerService,
                governanceService,
                agentRuntimeDispatcher,
                chatSessionRepository,
                toolRuntimeContext,
                messageBusService,
                memoAutoSync,
                titleGenerator,
                chatService,
                toolRuntimeContext != null ? toolRuntimeContext.getFts5SearchService() : null,
                null,
                toolRuntimeContext != null
                        ? toolRuntimeContext.getDialecticUserModelingService()
                        : null);
    }

    public MessagePipeline(
            AppContext repository,
            AgentService agentService,
            ProviderService providerService,
            GovernanceService governanceService,
            AgentRuntimeDispatcher agentRuntimeDispatcher,
            ChatSessionRepository chatSessionRepository,
            ToolRuntimeContext toolRuntimeContext,
            MessageBusService messageBusService,
            MemoAutoSync memoAutoSync,
            SessionTitleGenerator titleGenerator,
            ChatService chatService,
            Fts5SearchService fts5SearchService,
            ExperienceReflectionService experienceReflectionService,
            DialecticUserModelingService dialecticUserModelingService) {
        this(
                repository,
                agentService,
                providerService,
                governanceService,
                agentRuntimeDispatcher,
                chatSessionRepository,
                toolRuntimeContext,
                messageBusService,
                memoAutoSync,
                titleGenerator,
                chatService,
                fts5SearchService,
                experienceReflectionService,
                dialecticUserModelingService,
                new ModelRoutingService(repository, providerService));
    }

    public MessagePipeline(
            AppContext repository,
            AgentService agentService,
            ProviderService providerService,
            GovernanceService governanceService,
            AgentRuntimeDispatcher agentRuntimeDispatcher,
            ChatSessionRepository chatSessionRepository,
            ToolRuntimeContext toolRuntimeContext,
            MessageBusService messageBusService,
            MemoAutoSync memoAutoSync,
            SessionTitleGenerator titleGenerator,
            ChatService chatService,
            Fts5SearchService fts5SearchService,
            ExperienceReflectionService experienceReflectionService,
            DialecticUserModelingService dialecticUserModelingService,
            ModelRoutingService modelRoutingService) {
        this.repository = repository;
        this.agentService = agentService;
        this.providerService = providerService;
        this.governanceService = governanceService;
        this.agentRuntimeDispatcher = agentRuntimeDispatcher;
        this.chatSessionRepository = chatSessionRepository;
        this.toolRuntimeContext = toolRuntimeContext;
        this.messageBusService = messageBusService;
        this.memoAutoSync = memoAutoSync;
        this.titleGenerator = titleGenerator;
        this.chatService = chatService;
        this.fts5SearchService = fts5SearchService;
        this.experienceReflectionService = experienceReflectionService;
        this.dialecticUserModelingService = dialecticUserModelingService;
        this.modelRoutingService =
                modelRoutingService != null
                        ? modelRoutingService
                        : new ModelRoutingService(repository, providerService);
    }

    /**
     * Send a message to the large language model and process the streaming response.
     * Note: This method will not only send the current prompt, but also load the entire session history (memory) through reactAgent.loadIfExists,
     * thereby sending the context of the entire session to the large model at once.
     *
     * @param agent       The current agent information processing the message
     * @param provider    The model provider information
     * @param modelId     The specific model ID used
     * @param sessionInfo The current chat session information
     * @param prompt      The latest prompt sent by the user (message content)
     * @param callback    Callback interface for processing the streaming response content from the model
     */
    public void sendMessage(
            AgentInfo agent,
            ProviderInfo provider,
            String modelId,
            ChatSessionInfo sessionInfo,
            String prompt,
            StreamCallback callback) {
        sendMessage(agent, provider, modelId, sessionInfo, prompt, List.of(), callback);
    }

    public void sendMessage(
            AgentInfo agent,
            ProviderInfo provider,
            String modelId,
            ChatSessionInfo sessionInfo,
            String prompt,
            List<Path> attachmentPaths,
            StreamCallback callback) {
        sendMessage(
                agent, provider, modelId, sessionInfo, prompt, attachmentPaths, Map.of(), callback);
    }

    public void sendMessage(
            AgentInfo agent,
            ProviderInfo provider,
            String modelId,
            ChatSessionInfo sessionInfo,
            String prompt,
            List<Path> attachmentPaths,
            Map<String, Object> route,
            StreamCallback callback) {
        String sessionId =
                (sessionInfo != null && sessionInfo.getId() != null)
                        ? sessionInfo.getId()
                        : "default";
        TurnLease lease;
        try {
            lease = chatService.getTurnGate().acquire(sessionId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.log(
                    Level.WARNING,
                    "Interrupted while waiting for session turn lease: {0}",
                    sessionId);
            return;
        } catch (TurnBusyException e) {
            LOGGER.log(Level.WARNING, "Session turn busy: {0}", sessionId);
            return;
        }
        String completedText = "";
        boolean started = false;
        try {
            ExecutionModelOverride callOverride = extractExecutionOverride(route);
            ResolvedExecutionPlan executionPlan =
                    modelRoutingService.resolve(
                            agent, sessionInfo, provider, modelId, callOverride);
            ProviderInfo effectiveProvider =
                    executionPlan.primarySpec() != null
                            ? executionPlan.primarySpec().provider()
                            : provider;
            String effectiveModelId =
                    executionPlan.primarySpec() != null
                            ? executionPlan.primarySpec().modelId()
                            : modelId;

            LOGGER.log(
                    Level.INFO,
                    "Large model invocation started: agent={0}, mode={1}, provider={2}, model={3},"
                            + " executor={4}, session={5}",
                    new Object[] {
                        agent.getId(),
                        executionPlan.effectiveMode(),
                        effectiveProvider.getId(),
                        effectiveModelId,
                        executionPlan.isOrchestratorActive()
                                ? executionPlan.executorSpec().providerId()
                                        + "/"
                                        + executionPlan.executorSpec().modelId()
                                : "none",
                        sessionInfo.getId()
                    });
            toolRuntimeContext.currentAgent = agent;
            // Get previous history to determine if this is the first message
            List<Msg> history = chatService.loadHistory(agent.getId(), sessionInfo.getId());
            boolean firstUserMessage = history.isEmpty();
            // If the session has no custom name, generate a temporary placeholder name based on the
            // first message
            if (prompt != null && !prompt.isBlank()) {
                maybeSetPlaceholderSessionName(sessionInfo, prompt);
            }
            AgentConfiguration config = repository.loadAgentConfig(agent.getId());
            // 1. Build the core HarnessAgent agent
            String channel =
                    sessionInfo == null || sessionInfo.getChannel() == null
                            ? ChannelIds.CONSOLE
                            : sessionInfo.getChannel();
            AgentStateStore sessionStore = repository.agentStateStore();
            boolean includeChatHistory = resolveIncludeChatHistory(route);
            AgentStateStore activeStateStore =
                    includeChatHistory
                            ? sessionStore
                            : new CachingAgentStateStore(new InMemoryAgentStateStore());
            // Append title generation instructions to the first message, asking the LLM to output
            // [TITLE: xxx] at the end of the main reply
            // Note: The instruction text will be persisted by AgentScope along with the user
            // message, therefore in partsOf()
            // when reading history, this instruction will be automatically stripped to avoid dirty
            // data when reopening the session.
            String effectivePrompt = prompt;
            if (prompt != null && firstUserMessage && config.isAutoGenerateSessionTitle()) {
                effectivePrompt = prompt + EMBEDDED_TITLE_INSTRUCTION;
            }
            if (!includeChatHistory) {
                LOGGER.log(
                        Level.INFO,
                        "Stateless inference mode enabled (includeChatHistory=false): agent={0},"
                                + " session={1}",
                        new Object[] {agent.getId(), sessionInfo.getId()});
            }
            ResolvedExecutionPlan activePlan = executionPlan;
            HarnessAgent reactAgent =
                    includeChatHistory
                            ? agentRuntimeDispatcher.buildAgent(
                                    agent, activePlan, config, channel, sessionInfo.getId())
                            : agentRuntimeDispatcher.buildAgent(
                                    agent,
                                    activePlan,
                                    config,
                                    channel,
                                    sessionInfo.getId(),
                                    activeStateStore,
                                    true);
            // 2. Wrap the message currently sent by the user into a Msg object
            Msg userMsg =
                    (prompt != null || (attachmentPaths != null && !attachmentPaths.isEmpty()))
                            ? buildUserMessage(
                                    agent,
                                    sessionInfo,
                                    effectivePrompt,
                                    attachmentPaths,
                                    agentRuntimeDispatcher.selectedModelSupportsImage(
                                            effectiveProvider, effectiveModelId),
                                    agentRuntimeDispatcher.selectedModelSupportsVideo(
                                            effectiveProvider, effectiveModelId))
                            : null;
            boolean hasError = false;
            // ── Initialize tracker components ──────────────────────────────────
            PendingApprovalTracker approvalTracker = new PendingApprovalTracker(governanceService);
            // Declare streaming event handler
            String executorLabel =
                    executionPlan.isOrchestratorActive() && executionPlan.executorSpec() != null
                            ? executionPlan.executorSpec().modelId()
                            : null;
            StreamingEventHandler eventHandler =
                    new StreamingEventHandler(
                            approvalTracker,
                            callback,
                            agent.getId(),
                            sessionInfo.getId(),
                            effectiveProvider.getId(),
                            effectiveModelId,
                            channel,
                            sessionInfo.getUserId(),
                            route,
                            executorLabel);
            if (executionPlan.hasDegradationHint()) {
                emitPart(
                        eventHandler.getFinalParts(),
                        callback,
                        ChatMessagePart.HINT,
                        "HINT",
                        "",
                        "",
                        "Warning: " + executionPlan.degradationHint(),
                        true);
            }

            agentService.markTaskStarted(agent.getId());
            chatService.markSessionRunning(sessionInfo.getId());
            started = true;
            String runtimeUserId =
                    sessionInfo != null && sessionInfo.getUserId() != null
                            ? sessionInfo.getUserId()
                            : "";
            String runtimeSessionId =
                    sessionInfo != null && sessionInfo.getId() != null
                            ? sessionInfo.getId()
                            : "default";
            try {
                int attempts = 0;
                int maxRetries = agent.getMaxRetries();
                boolean success = false;
                boolean usingFallback = false;
                ProviderInfo activeProvider = effectiveProvider;
                String activeModelId = effectiveModelId;

                while (attempts <= maxRetries && !success) {
                    try {
                        LOGGER.log(
                                Level.INFO,
                                "Large model streaming event processing started: agent={0},"
                                        + " session={1}, attempt={2}",
                                new Object[] {agent.getId(), sessionInfo.getId(), attempts});
                        DeliveryMode deliveryMode = resolveDeliveryMode(route);
                        RuntimeContext.Builder rcBuilder =
                                RuntimeContext.builder()
                                        .userId(runtimeUserId)
                                        .sessionId(runtimeSessionId)
                                        .put(
                                                EmailclawArtifactDeliveryTarget
                                                        .CONTEXT_KEY_PARENT_SESSION_ID,
                                                runtimeSessionId);
                        if (activePlan.isOrchestratorActive()
                                && (deliveryMode == DeliveryMode.FINAL
                                        || ChannelIds.EMAILCLAW.equalsIgnoreCase(channel)
                                        || "cron".equalsIgnoreCase(channel))) {
                            rcBuilder.put(AgentSpawnTool.CTX_FORCE_SYNC, true);
                            rcBuilder.put(
                                    AgentSpawnTool.CTX_FORCE_SYNC_TIMEOUT_SECONDS,
                                    Math.max(
                                            60,
                                            activePlan
                                                    .policySnapshot()
                                                    .getExecutorSyncTimeoutSeconds()));
                        }
                        if (!includeChatHistory) {
                            rcBuilder.put(
                                    PlanToHintMiddleware.CONTEXT_KEY_INCLUDE_CHAT_HISTORY, false);
                        }
                        if (toolRuntimeContext != null
                                && toolRuntimeContext.activeProject != null) {
                            rcBuilder.put("projectId", toolRuntimeContext.activeProject.getId());
                            rcBuilder.put(
                                    "projectName", toolRuntimeContext.activeProject.getName());
                            rcBuilder.put(ProjectInfo.class, toolRuntimeContext.activeProject);
                        }
                        if (deliveryMode != null) {
                            rcBuilder.put(DeliveryMode.class, deliveryMode);
                            rcBuilder.put(
                                    AdaptiveFinalAnswerFilterMiddleware.CONTEXT_KEY_DELIVERY_MODE,
                                    deliveryMode);
                        }
                        if (agent != null) {
                            rcBuilder.put(AgentInfo.class, agent);
                        }
                        if (config != null) {
                            rcBuilder.put(AgentConfiguration.class, config);
                        }
                        RuntimeContext runtimeContext = rcBuilder.build();
                        StreamingEventHandler currentHandler = eventHandler;
                        List<Msg> inputMsgs = userMsg != null ? List.of(userMsg) : List.of();
                        AgentRun<AgentEvent> agentRun =
                                reactAgent.prepareRun(inputMsgs, runtimeContext);
                        if (sessionInfo != null && sessionInfo.getId() != null) {
                            activeRuns.put(sessionInfo.getId(), agentRun);
                        }
                        try {
                            agentRun.stream()
                                    .doOnNext(event -> currentHandler.handleEvent(event))
                                    .doOnComplete(
                                            () -> {
                                                // Event Sourcing reordering has been handled
                                                // internally
                                                // by the AgentScope framework.
                                            })
                                    .blockLast(
                                            Duration.ofSeconds(
                                                    config.effectiveTaskExecutionTimeoutSeconds()));
                        } finally {
                            if (sessionInfo != null && sessionInfo.getId() != null) {
                                activeRuns.remove(sessionInfo.getId());
                            }
                        }

                        success = true;
                        hasError = false;

                        if (usingFallback) {
                            emitPart(
                                    eventHandler.getFinalParts(),
                                    callback,
                                    ChatMessagePart.HINT,
                                    "HINT",
                                    "",
                                    "",
                                    "⚠️ Primary model unavailable, system has automatically"
                                            + " downgraded to fallback model ["
                                            + agent.getFallbackModelId()
                                            + "] for reply.",
                                    true);
                        }

                    } catch (Throwable e) {
                        hasError = true;
                        attempts++;
                        LOGGER.log(
                                Level.WARNING,
                                "Streaming conversation execution failed, attempt " + attempts,
                                e);

                        if (attempts <= maxRetries) {
                            try {
                                Thread.sleep(1000L * attempts);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                            }
                            if (!includeChatHistory) {
                                if (reactAgent != null) {
                                    try {
                                        reactAgent.close();
                                    } catch (Exception closeErr) {
                                        LOGGER.log(
                                                Level.WARNING,
                                                "reactAgent.close() before retry failed",
                                                closeErr);
                                    }
                                }
                                activeStateStore =
                                        new CachingAgentStateStore(new InMemoryAgentStateStore());
                                reactAgent =
                                        agentRuntimeDispatcher.buildAgent(
                                                agent,
                                                activePlan,
                                                config,
                                                channel,
                                                sessionInfo.getId(),
                                                activeStateStore,
                                                true);
                            }
                        } else if (!usingFallback
                                && activePlan.primaryFallbackSpec() != null
                                && !activePlan.primaryFallbackSpec().modelId().isBlank()) {
                            // Trigger fallback
                            usingFallback = true;
                            attempts = 0;
                            ResolvedModelSpec fbSpec = activePlan.primaryFallbackSpec();
                            LOGGER.log(
                                    Level.INFO,
                                    "Primary model exceeded max retries, attempting to switch to"
                                            + " fallback model: {0}",
                                    fbSpec.modelId());

                            activeProvider = fbSpec.provider();
                            activeModelId = fbSpec.modelId();
                            activePlan =
                                    new ResolvedExecutionPlan(
                                            activePlan.effectiveMode(),
                                            activePlan.engineStrategy(),
                                            activePlan.delegationMode(),
                                            fbSpec,
                                            null,
                                            activePlan.executorSpec(),
                                            activePlan.executorFallbackSpec(),
                                            activePlan.policySnapshot(),
                                            activePlan.resolutionSource(),
                                            activePlan.degradationHint());
                            if (reactAgent != null) {
                                try {
                                    reactAgent.close();
                                } catch (Exception closeErr) {
                                    LOGGER.log(
                                            Level.WARNING,
                                            "reactAgent.close() before fallback failed",
                                            closeErr);
                                }
                            }
                            if (!includeChatHistory) {
                                activeStateStore =
                                        new CachingAgentStateStore(new InMemoryAgentStateStore());
                            }
                            reactAgent =
                                    includeChatHistory
                                            ? agentRuntimeDispatcher.buildAgent(
                                                    agent,
                                                    activePlan,
                                                    config,
                                                    channel,
                                                    sessionInfo.getId())
                                            : agentRuntimeDispatcher.buildAgent(
                                                    agent,
                                                    activePlan,
                                                    config,
                                                    channel,
                                                    sessionInfo.getId(),
                                                    activeStateStore,
                                                    true);

                            String fbExecutorLabel =
                                    activePlan.isOrchestratorActive()
                                                    && activePlan.executorSpec() != null
                                            ? activePlan.executorSpec().modelId()
                                            : null;
                            eventHandler =
                                    new StreamingEventHandler(
                                            approvalTracker,
                                            callback,
                                            agent.getId(),
                                            sessionInfo.getId(),
                                            activeProvider.getId(),
                                            activeModelId,
                                            channel,
                                            sessionInfo.getUserId(),
                                            route,
                                            fbExecutorLabel);
                        } else {
                            LOGGER.log(
                                    Level.SEVERE,
                                    "Streaming conversation final execution failed",
                                    e);
                            String err =
                                    "\n[Error] " + e.getClass().getName() + ": " + e.getMessage();
                            emitPart(
                                    eventHandler.getFinalParts(),
                                    callback,
                                    ChatMessagePart.ERROR,
                                    "ERROR",
                                    "",
                                    "",
                                    err,
                                    true);
                            break;
                        }
                    }
                }
            } finally {
                try {
                    chatService.markSessionFinished(sessionInfo.getId());
                } catch (Exception markErr) {
                    LOGGER.log(Level.WARNING, "markSessionFinished failed (ignored)", markErr);
                }
                try {
                    agentService.markTaskFinished(agent.getId());
                } catch (Exception markErr) {
                    LOGGER.log(Level.WARNING, "markTaskFinished failed (ignored)", markErr);
                }
                if (reactAgent != null) {
                    try {
                        reactAgent.close();
                    } catch (Exception closeErr) {
                        LOGGER.log(Level.WARNING, "reactAgent.close() failed", closeErr);
                    }
                }
                started = false;
            }
            // Get aggregated streaming parts from StreamingEventHandler
            List<ChatMessagePart> finalParts = eventHandler.getFinalParts();
            Msg completedMsg =
                    Msg.builder()
                            .name(ChatMessageRoles.ASSISTANT)
                            .role(MsgRole.ASSISTANT)
                            .content(toContentBlocks(finalParts))
                            .timestamp(LocalDateTime.now().toString())
                            .build();
            completedText = completedMsg.getTextContent();
            if (hasError) {
                // When an exception occurs, the Reactor stream of AgentScope is interrupted,
                // usually not triggering the default persistence operation.
                // Therefore, we must manually flush the user input of this round and the output
                // containing the error information to disk, to prevent record loss.
                if (userMsg != null) {
                    Msg errorUserMsg =
                            Msg.builder()
                                    .name(ChatMessageRoles.USER)
                                    .role(MsgRole.USER)
                                    .content(
                                            List.of(
                                                    TextBlock.builder()
                                                            .text(userMsg.getTextContent())
                                                            .build()))
                                    .timestamp(userMsg.getTimestamp())
                                    .build();
                    chatService.appendHistoryMsg(agent.getId(), sessionInfo.getId(), errorUserMsg);
                }
                chatService.appendHistoryMsg(agent.getId(), sessionInfo.getId(), completedMsg);
            } else if (!includeChatHistory) {
                Optional<AgentState> ephemeralState =
                        activeStateStore.get(
                                runtimeUserId, runtimeSessionId, AGENT_STATE_KEY, AgentState.class);
                if (ephemeralState.isEmpty()) {
                    ephemeralState =
                            activeStateStore.get(
                                    null, runtimeSessionId, AGENT_STATE_KEY, AgentState.class);
                }
                List<Msg> turnMsgs = ephemeralState.map(AgentState::getContext).orElse(List.of());
                if (!turnMsgs.isEmpty()) {
                    chatSessionRepository.appendHistoryMsgs(
                            agent.getId(), sessionInfo.getId(), turnMsgs);
                } else {
                    List<Msg> fallbackMsgs = new ArrayList<>();
                    if (userMsg != null) {
                        fallbackMsgs.add(userMsg);
                    }
                    fallbackMsgs.add(completedMsg);
                    chatSessionRepository.appendHistoryMsgs(
                            agent.getId(), sessionInfo.getId(), fallbackMsgs);
                }
            }
            recordUsage(
                    agent.getId(),
                    effectiveProvider.getId(),
                    effectiveModelId,
                    prompt != null ? prompt : "",
                    completedText,
                    eventHandler);
            // Use PostStreamHandler to execute post-processing logic (title generation, memory
            // synchronization, internal communication reply)
            if (!hasError) {
                ProviderInfo auxProvider = effectiveProvider;
                String auxModelId = effectiveModelId;
                if (activePlan.isOrchestratorActive()
                        && activePlan.policySnapshot().isRouteAuxiliaryTasksToExecutor()
                        && activePlan.executorSpec() != null) {
                    auxProvider = activePlan.executorSpec().provider();
                    auxModelId = activePlan.executorSpec().modelId();
                } else {
                    ResolvedModelSpec auxSpec =
                            modelRoutingService.resolveAuxiliaryModel(agent).orElse(null);
                    if (auxSpec != null
                            && auxSpec.provider() != null
                            && !auxSpec.modelId().isBlank()) {
                        auxProvider = auxSpec.provider();
                        auxModelId = auxSpec.modelId();
                    }
                }
                PostStreamHandler postHandler =
                        new PostStreamHandler(
                                activeStateStore,
                                sessionInfo,
                                agent.getId(),
                                memoAutoSync,
                                chatService,
                                titleGenerator,
                                fts5SearchService,
                                experienceReflectionService,
                                dialecticUserModelingService,
                                agent,
                                auxProvider,
                                auxModelId);
                postHandler.executePostProcessing(
                        prompt,
                        completedText,
                        firstUserMessage && prompt != null,
                        config.isAutoGenerateSessionTitle());
            }
            LOGGER.log(Level.INFO, "Final result output started: session={0}", sessionInfo.getId());
            safeOnCompleted(callback, completedMsg);
        } catch (Throwable fatal) {
            LOGGER.log(Level.SEVERE, "sendMessage encountered unhandled exception", fatal);
            if (started) {
                try {
                    chatService.markSessionFinished(sessionInfo.getId());
                } catch (Exception ignore) {
                    LOGGER.log(
                            Level.FINE,
                            "markSessionFinished secondary fallback failed (ignored)",
                            ignore);
                }
                try {
                    agentService.markTaskFinished(agent.getId());
                } catch (Exception ignore) {
                    LOGGER.log(
                            Level.FINE,
                            "markTaskFinished secondary fallback failed (ignored)",
                            ignore);
                }
            }
            String fatalText = "[Error] " + fatal.getClass().getName() + ": " + fatal.getMessage();
            ChatMessagePart fatalPart =
                    ChatMessagePart.block(ChatMessagePart.ERROR, "ERROR", fatalText);
            Msg fatalMsg =
                    Msg.builder()
                            .name(ChatMessageRoles.ASSISTANT)
                            .role(MsgRole.ASSISTANT)
                            .content(List.of(TextBlock.builder().text(fatalText).build()))
                            .timestamp(LocalDateTime.now().toString())
                            .build();
            if (prompt != null) {
                Msg fatalUserMsg =
                        Msg.builder()
                                .name(ChatMessageRoles.USER)
                                .role(MsgRole.USER)
                                .content(List.of(TextBlock.builder().text(prompt).build()))
                                .timestamp(LocalDateTime.now().toString())
                                .build();
                chatService.appendHistoryMsg(agent.getId(), sessionInfo.getId(), fatalUserMsg);
            }
            chatService.appendHistoryMsg(agent.getId(), sessionInfo.getId(), fatalMsg);
            ChatService.safeOnPart(callback, fatalPart, true);
            safeOnCompleted(callback, fatalMsg);
        } finally {
            lease.close();
        }
    }

    /**
     * If the session has no name, temporarily intercept a segment of text from the user input as the session name.
     */
    private void maybeSetPlaceholderSessionName(ChatSessionInfo session, String prompt) {
        String current = session.getName() == null ? "" : session.getName().trim();
        if (!current.isBlank()
                && !"New Chat".equalsIgnoreCase(current)
                && !"New Task".equalsIgnoreCase(current)) {
            LOGGER.log(
                    Level.FINE,
                    "Session already has custom name, skipping placeholder setting: session={0},"
                            + " name={1}",
                    new Object[] {session.getId(), current});
            return;
        }
        String fallback = truncateSessionName(prompt, session.getKind());
        if (fallback.isBlank()) {
            return;
        }
        session.setName(fallback);
        chatService.updateSession(session);
        LOGGER.log(
                Level.INFO,
                "Session placeholder name setting completed: session={0}, name={1}",
                new Object[] {session.getId(), fallback});
    }

    private Msg buildUserMessage(
            AgentInfo agent,
            ChatSessionInfo sessionInfo,
            String prompt,
            List<Path> attachmentPaths,
            boolean supportsImage,
            boolean supportsVideo) {
        List<ChatService.StagedAttachment> staged =
                chatService.stageAttachments(agent, sessionInfo, attachmentPaths);
        List<ContentBlock> content = new ArrayList<>();
        String textPrompt = prompt == null ? "" : prompt;
        if (textPrompt.isBlank() && !staged.isEmpty()) {
            textPrompt = "Please review the files I uploaded and provide assistance.";
        }
        if (!textPrompt.isBlank()) {
            content.add(TextBlock.builder().text(textPrompt).build());
        }
        List<String> nonMediaHints = new ArrayList<>();
        for (ChatService.StagedAttachment item : staged) {
            if (chatService.isImageFile(item.path) && supportsImage) {
                Base64Source source = chatService.toBase64Source(item.path, "image/png");
                if (source != null) {
                    content.add(ImageBlock.builder().source(source).build());
                    continue;
                }
                nonMediaHints.add(
                        item.relativePath
                                + " (Original filename: "
                                + item.originalName
                                + ", Image encoding failed)");
            } else if (chatService.isVideoFile(item.path) && supportsVideo) {
                Base64Source source = chatService.toBase64Source(item.path, "video/mp4");
                if (source != null) {
                    content.add(VideoBlock.builder().source(source).build());
                    continue;
                }
                nonMediaHints.add(
                        item.relativePath
                                + " (Original filename: "
                                + item.originalName
                                + ", Video encoding failed)");
            } else {
                nonMediaHints.add(
                        item.relativePath + " (Original filename: " + item.originalName + ")");
                String inline = chatService.inlineTextAttachment(item.path);
                if (!inline.isBlank()) {
                    nonMediaHints.add("`" + item.relativePath + "` Content excerpt:\n" + inline);
                }
            }
        }
        if (!nonMediaHints.isEmpty()) {
            StringBuilder hint = new StringBuilder();
            if (!content.isEmpty()) {
                hint.append("\n\n");
            }
            hint.append("The following files have been attached, please read as needed:\n");
            for (String line : nonMediaHints) {
                hint.append("- ").append(line).append('\n');
            }
            content.add(TextBlock.builder().text(hint.toString().trim()).build());
        }
        if (content.isEmpty()) {
            content.add(TextBlock.builder().text("").build());
        }
        return Msg.builder()
                .name(ChatMessageRoles.USER)
                .role(MsgRole.USER)
                .content(content)
                .timestamp(LocalDateTime.now().toString())
                .build();
    }

    private String truncateSessionName(String prompt, String kind) {
        String line = (prompt == null ? "" : prompt).trim().replace("\n", " ");
        if (line.isBlank()) {
            return ChatSessionInfo.KIND_TASK.equals(kind) ? "New Task" : "New Chat";
        }
        return line.length() > 30 ? line.substring(0, 30).trim() + "…" : line;
    }

    /**
     * Record the Token usage of this conversation and the statistics of the agent (such as the number of conversations).
     * This is a simple estimation logic, roughly calculating the number of Tokens by dividing the character length by 4.
     *
     * @param agentId    Agent ID
     * @param providerId Model provider ID
     * @param modelId    Used model ID
     * @param prompt     Message content sent by user
     * @param output     Message content returned by large model
     */
    private void recordUsage(
            String agentId,
            String providerId,
            String modelId,
            String prompt,
            String output,
            StreamingEventHandler handler) {
        String today = LocalDate.now().toString();
        List<TokenUsageRecord> usage = repository.loadTokenUsage();
        if (handler != null && handler.hasModelUsage() && !handler.getUsageByModel().isEmpty()) {
            // Merge buckets with identical (providerId, modelId, role) while separating distinct
            // models and orchestration roles (orchestrator vs executor vs explorer vs single).
            Map<String, long[]> mergedByModelRole = new java.util.LinkedHashMap<>();
            Map<String, String[]> keysByModelRole = new java.util.LinkedHashMap<>();
            for (Map.Entry<
                            StreamingEventHandler.ModelUsageKey,
                            StreamingEventHandler.ModelUsageTotals>
                    entry : handler.getUsageByModel().entrySet()) {
                String pId =
                        entry.getKey().providerId().isBlank()
                                ? providerId
                                : entry.getKey().providerId();
                String mId =
                        entry.getKey().modelId().isBlank() ? modelId : entry.getKey().modelId();
                String role =
                        entry.getKey().role() == null || entry.getKey().role().isBlank()
                                ? TokenUsageRecord.DEFAULT_ROLE
                                : entry.getKey().role().trim().toLowerCase();
                String compositeKey = pId + "\u0000" + mId + "\u0000" + role;
                keysByModelRole.putIfAbsent(compositeKey, new String[] {pId, mId, role});
                long[] sums =
                        mergedByModelRole.computeIfAbsent(compositeKey, ignored -> new long[3]);
                sums[0] += entry.getValue().inputTokens();
                sums[1] += entry.getValue().outputTokens();
                sums[2] += entry.getValue().cachedTokens();
            }
            for (Map.Entry<String, long[]> entry : mergedByModelRole.entrySet()) {
                String[] pmr = keysByModelRole.get(entry.getKey());
                long[] sums = entry.getValue();
                usage.add(
                        new TokenUsageRecord(
                                today, pmr[0], pmr[1], sums[0], sums[1], sums[2], pmr[2]));
                LOGGER.log(
                        Level.INFO,
                        "Recorded token usage: agent={0}, provider={1}, model={2}, role={3},"
                                + " promptTokens={4}, completionTokens={5}, cachedTokens={6}"
                                + " (source: ModelCallEndEvent)",
                        new Object[] {agentId, pmr[0], pmr[1], pmr[2], sums[0], sums[1], sums[2]});
            }
        } else {
            long promptTokens = Math.max(1, prompt.length() / 4L);
            long completionTokens = Math.max(1, output.length() / 4L);
            usage.add(
                    new TokenUsageRecord(
                            today,
                            providerId,
                            modelId,
                            promptTokens,
                            completionTokens,
                            0,
                            TokenUsageRecord.DEFAULT_ROLE));
            LOGGER.log(
                    Level.INFO,
                    "Recorded token usage: agent={0}, provider={1}, model={2}, promptTokens={3},"
                            + " completionTokens={4}, cachedTokens=0 (source: estimated)",
                    new Object[] {agentId, providerId, modelId, promptTokens, completionTokens});
        }
        repository.saveTokenUsage(usage);
        List<AgentStatRecord> stats = repository.loadAgentStats();
        AgentStatRecord s = new AgentStatRecord(today, agentId, 1, 0);
        stats.add(s);
        repository.saveAgentStats(stats);
    }

    private static ExecutionModelOverride extractExecutionOverride(Map<String, Object> route) {
        if (route == null || route.isEmpty()) {
            return ExecutionModelOverride.none();
        }
        Object raw = route.get(ROUTE_KEY_EXECUTION_OVERRIDE);
        if (raw instanceof ExecutionModelOverride override) {
            return override;
        }
        return ExecutionModelOverride.none();
    }

    /**
     * Write a streaming increment simultaneously to the aggregate result and the UI callback.
     *
     * <p>{@code forceNew=true} means a new UI block must be opened; otherwise it will preferentially append to the last segment of the same type and ID.
     */
    private void emitPart(
            List<ChatMessagePart> aggregateParts,
            StreamCallback callback,
            String type,
            String title,
            String id,
            String toolName,
            String delta,
            boolean forceNew) {
        ChatService.emitPartStatic(
                aggregateParts, callback, type, title, id, toolName, delta, forceNew);
    }

    private void safeOnCompleted(StreamCallback callback, Msg message) {
        if (callback == null) {
            return;
        }
        try {
            callback.onCompleted(message);
        } catch (Exception callbackErr) {
            LOGGER.log(Level.WARNING, "onCompleted callback exception (ignored)", callbackErr);
        }
    }

    /**
     * Losslessly convert {@link ChatMessagePart} list to AgentScope {@link ContentBlock} list.
     *
     * <p>Inverse operation with {@link #partsOf(Msg)}, ensuring the complete reversibility of {@code ChatMessagePart → ContentBlock → Msg}.
     * Tool call arguments ({@code toolInput}) and multimodal sub-parts ({@code subParts}) are also preserved.
     */
    public List<ContentBlock> toContentBlocks(List<ChatMessagePart> parts) {
        List<ContentBlock> blocks = new ArrayList<>();
        if (parts == null) {
            return blocks;
        }
        for (ChatMessagePart part : parts) {
            if (part == null) {
                continue;
            }
            String type = ChatMessagePart.normalizeType(part.getType());
            switch (type) {
                case ChatMessagePart.TEXT:
                    if (part.getText() != null && !part.getText().isEmpty()) {
                        blocks.add(TextBlock.builder().text(part.getText()).build());
                    }
                    break;
                case ChatMessagePart.THINKING:
                    if (part.getText() != null && !part.getText().isEmpty()) {
                        String cleanThinking = ChatService.sanitizeThinkingText(part.getText());
                        blocks.add(ThinkingBlock.builder().thinking(cleanThinking).build());
                    }
                    break;
                case ChatMessagePart.TOOL_CALL:
                    {
                        String toolId =
                                part.getId() == null || part.getId().isBlank() ? "" : part.getId();
                        String toolName =
                                part.getToolName() == null || part.getToolName().isBlank()
                                        ? "unknown"
                                        : part.getToolName();
                        Map<String, Object> input =
                                part.getToolInput() != null && !part.getToolInput().isEmpty()
                                        ? part.getToolInput()
                                        : chatService.parseJsonStringToMap(part.getText());
                        blocks.add(
                                ToolUseBlock.builder()
                                        .id(toolId)
                                        .name(toolName)
                                        .input(input)
                                        .content(part.getText())
                                        .build());
                        break;
                    }
                case ChatMessagePart.TOOL_RESULT:
                    {
                        String toolId =
                                part.getId() == null || part.getId().isBlank() ? "" : part.getId();
                        String toolName =
                                part.getToolName() == null || part.getToolName().isBlank()
                                        ? "unknown"
                                        : part.getToolName();
                        List<ContentBlock> output;
                        if (part.getSubParts() != null && !part.getSubParts().isEmpty()) {
                            output = toContentBlocks(part.getSubParts());
                        } else {
                            output =
                                    List.of(
                                            TextBlock.builder()
                                                    .text(
                                                            part.getText() == null
                                                                    ? ""
                                                                    : part.getText())
                                                    .build());
                        }
                        blocks.add(
                                ToolResultBlock.builder()
                                        .id(toolId)
                                        .name(toolName)
                                        .output(output)
                                        .build());
                        break;
                    }
                case ChatMessagePart.HINT:
                    blocks.add(new HintBlock("", part.getText() == null ? "" : part.getText(), ""));
                    break;
                case ChatMessagePart.ERROR:
                    blocks.add(
                            TextBlock.builder()
                                    .text(
                                            "[ERROR] "
                                                    + (part.getText() == null
                                                            ? ""
                                                            : part.getText()))
                                    .build());
                    break;
                default:
                    if (part.getText() != null && !part.getText().isEmpty()) {
                        blocks.add(TextBlock.builder().text(part.getText()).build());
                    }
                    break;
            }
        }
        return blocks;
    }

    /**
     * Drain the agent_chat inbox of the current agent, replying the inference result to the waiting caller agent.
     *
     * <p>Prioritize using the context registered by runWakeup() in {@link #pendingAgentChatReplies};
     * if not exists, fallback to draining the {@code agentscope:inbox:agent:{agentId}} queue.
     */
    void drainAndReplyAgentChat(String projectId, String agentId, String responseText) {
        MessageBus bus = messageBusService.getMessageBus(projectId);
        // 1) Prioritize checking pending reply contexts registered by runWakeup()
        AgentChatPending pending;
        synchronized (this) {
            pending = pendingAgentChatReplies.remove(agentId);
        }
        if (pending != null) {
            Map<String, Object> reply = new HashMap<>();
            reply.put("result", responseText);
            reply.put("correlationId", pending.correlationId());
            bus.queuePush(pending.replyTo(), reply).block();
            LOGGER.log(
                    Level.FINE,
                    "Internal agent communication reply sent (pending context): {0}",
                    pending.replyTo());
            return;
        }
        // 2) Fallback to inbox queue drain
        String inboxKey = "agentscope:inbox:agent:" + agentId;
        List<BusEntry> entries = bus.queueDrain(inboxKey, 10).block();
        if (entries == null || entries.isEmpty()) {
            return;
        }
        for (BusEntry entry : entries) {
            Map<String, Object> payload = entry.payload();
            if (!"agent_chat".equals(payload.get("type"))) {
                continue;
            }
            Object replyTo = payload.get("replyTo");
            if (replyTo == null || replyTo.toString().isBlank()) {
                continue;
            }
            Map<String, Object> reply = new HashMap<>();
            reply.put("result", responseText);
            reply.put("correlationId", payload.get("correlationId"));
            bus.queuePush(replyTo.toString(), reply).block();
            LOGGER.log(
                    Level.FINE,
                    "Internal agent communication reply sent (queueDrain): {0}",
                    replyTo);
        }
    }

    /**
     * Register a context waiting for agent_chat reply.
     * Called by WakeupDispatcherService.runWakeup(),
     * removed after consumption by drainAndReplyAgentChat().
     *
     * @param agentId       Target agent ID
     * @param replyTo       Reply queue name
     * @param correlationId Correlation ID
     */
    public synchronized void registerPendingAgentChatReply(
            String agentId, String replyTo, String correlationId) {
        if (replyTo != null && !replyTo.isBlank() && agentId != null && !agentId.isBlank()) {
            pendingAgentChatReplies.put(agentId, new AgentChatPending(replyTo, correlationId));
        }
    }

    public static String cutEmbeddedTitleInstruction(String text) {
        if (text != null && text.endsWith(EMBEDDED_TITLE_INSTRUCTION)) {
            return text.substring(0, text.length() - EMBEDDED_TITLE_INSTRUCTION.length());
        }

        return text;
    }

    private boolean resolveIncludeChatHistory(Map<String, Object> route) {
        if (route == null || route.isEmpty()) {
            return true;
        }
        Object flag = route.get(ROUTE_KEY_INCLUDE_CHAT_HISTORY);
        if (flag instanceof Boolean b) {
            return b;
        }
        if (flag instanceof String s) {
            return !"false".equalsIgnoreCase(s.trim());
        }
        return true;
    }

    private DeliveryMode resolveDeliveryMode(Map<String, Object> route) {
        if (route == null || route.isEmpty()) {
            return null;
        }
        Object modeObj = route.get("deliveryMode");
        if (modeObj instanceof DeliveryMode dm) {
            return dm;
        }
        if (modeObj instanceof String s) {
            return DeliveryMode.fromValue(s);
        }
        return null;
    }

    /**
     * Cancels an active agent run for the specified session.
     *
     * @param sessionId Session ID to cancel
     * @return true if the run was found and cancelled, false otherwise
     */
    public boolean cancelRun(String sessionId) {
        if (sessionId == null) {
            return false;
        }
        AgentRun<AgentEvent> run = activeRuns.get(sessionId);
        if (run != null) {
            LOGGER.log(Level.INFO, "Cancelling active AgentRun for session: {0}", sessionId);
            return run.cancel();
        }
        return false;
    }
}
