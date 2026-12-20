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
package ai.emailclaw.emailclaw.service.orchestrator;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.TextBlockEndEvent;
import io.agentscope.core.event.TextBlockStartEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentState;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import reactor.core.publisher.Flux;

/**
 * Single-session dual-model phase-routing middleware implementing the optional {@code
 * IN_SESSION_PHASE_SWITCH} Orchestrator engine strategy.
 *
 * <p>Manages a deterministic per-turn phase state machine within a single {@code HarnessAgent}
 * stream (zero subagent cold-start, shared conversation context):
 *
 * <pre>
 *   PLANNING (Orchestrator) ──[execution tool called]──► EXECUTING (Executor)
 *      │                                                    │         ▲
 *      └─[no tools: Fast-Path]──► END                       │         │ [Orchestrator re-plans /
 *                                                           │         │  issues remediation tools]
 *                [consecutive failures >= threshold] ───────┼──► ESCALATED (Orchestrator)
 *                [executor stops without tool calls] ───────┴──► REVIEWING (Orchestrator) ──► END
 * </pre>
 *
 * <p>Safety invariants enforced automatically:
 * <ol>
 *   <li><b>Cross-model {@link ThinkingBlock} sanitization</b>: strips provider-specific thinking
 *       blocks (and opaque reasoning signatures) from outgoing messages whenever switching models
 *       to prevent HTTP 400 signature validation failures.
 *   <li><b>Plan Mode affinity</b>: while {@code PlanModeContext.isPlanActive()} is true, reasoning
 *       remains pinned to the Orchestrator Model.
 *   <li><b>Clean final review</b>: when the Executor finishes execution and produces a candidate
 *       final answer without tool calls, held candidate text is handed to the Orchestrator in a
 *       fresh {@link ReasoningInput} review pass (so AgentScope builds a clean {@code
 *       ReasoningContext} and streams only the verified final answer without duplicate text).
 *   <li><b>Accurate token attribution</b>: stamps {@link ModelAttributionMiddleware} metadata onto
 *       every {@link ModelCallEndEvent} with the exact active provider, model, and role
 *       ({@code orchestrator} vs {@code executor}).
 * </ol>
 */
public final class OrchestratorPhaseRoutingMiddleware implements MiddlewareBase {

    private static final Logger LOGGER =
            Logger.getLogger(OrchestratorPhaseRoutingMiddleware.class.getName());

    public static final String META_ORCHESTRATOR_PHASE = "emailclaw.orchestrator_phase";

    private static final int MAX_REVIEW_CYCLES_PER_TURN = 3;

    private static final Set<String> PLAN_ONLY_TOOLS =
            Set.of("plan_enter", "plan_write", "plan_exit", "enter_plan_mode", "exit_plan_mode");

    private static final Pattern NON_ZERO_EXIT_CODE =
            Pattern.compile("(?i)(?:exit\\s*code|returncode)\\s*[:=]\\s*(-?[1-9]\\d*)");

    /** Active execution phase within a single agent turn. */
    public enum Phase {
        PLANNING,
        EXECUTING,
        ESCALATED,
        REVIEWING
    }

    private final Model orchestratorModel;
    private final String orchestratorProviderId;
    private final String orchestratorModelId;
    private final Model executorModel;
    private final String executorProviderId;
    private final String executorModelId;
    private final int maxConsecutiveFailures;
    private final boolean requireOrchestratorReview;

    private final AtomicReference<Phase> phase = new AtomicReference<>(Phase.PLANNING);
    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
    private final AtomicInteger reviewCycles = new AtomicInteger(0);
    private final AtomicBoolean hadExecutionToolsInTurn = new AtomicBoolean(false);
    private final AtomicReference<String> lastUsedModelName = new AtomicReference<>(null);
    private final Map<String, StringBuilder> actingTextBuffers = new ConcurrentHashMap<>();

    public OrchestratorPhaseRoutingMiddleware(
            Model orchestratorModel,
            String orchestratorProviderId,
            String orchestratorModelId,
            Model executorModel,
            String executorProviderId,
            String executorModelId,
            int maxConsecutiveFailures,
            boolean requireOrchestratorReview) {
        this.orchestratorModel =
                Objects.requireNonNull(orchestratorModel, "orchestratorModel must not be null");
        this.orchestratorProviderId =
                orchestratorProviderId == null ? "" : orchestratorProviderId.trim();
        this.orchestratorModelId = orchestratorModelId == null ? "" : orchestratorModelId.trim();
        this.executorModel =
                Objects.requireNonNull(executorModel, "executorModel must not be null");
        this.executorProviderId = executorProviderId == null ? "" : executorProviderId.trim();
        this.executorModelId = executorModelId == null ? "" : executorModelId.trim();
        this.maxConsecutiveFailures = Math.max(1, maxConsecutiveFailures);
        this.requireOrchestratorReview = requireOrchestratorReview;
    }

    /**
     * Runs outside {@link ModelAttributionMiddleware} (order 1000) so model swapping happens before
     * inner middlewares inspect {@code input.model()} and phase-accurate metadata is finalized on
     * the way out.
     */
    @Override
    public int order() {
        return 1100;
    }

    /** Returns the current phase of the state machine (for observability and testing). */
    public Phase currentPhase() {
        return phase.get();
    }

    @Override
    public Flux<AgentEvent> onAgent(
            Agent agent,
            RuntimeContext ctx,
            AgentInput input,
            Function<AgentInput, Flux<AgentEvent>> next) {
        phase.set(Phase.PLANNING);
        consecutiveFailures.set(0);
        reviewCycles.set(0);
        hadExecutionToolsInTurn.set(false);
        lastUsedModelName.set(null);
        actingTextBuffers.clear();
        return next.apply(input);
    }

    @Override
    public Flux<AgentEvent> onReasoning(
            Agent agent,
            RuntimeContext ctx,
            ReasoningInput input,
            Function<ReasoningInput, Flux<AgentEvent>> next) {
        if (isPlanModeActive(agent, ctx)) {
            phase.set(Phase.PLANNING);
        }

        Phase activePhase = phase.get();
        if (activePhase == Phase.ESCALATED) {
            ReasoningInput escalatedInput =
                    appendSyntheticReminder(
                            input,
                            "orchestrator_escalation",
                            "<system-reminder>\n"
                                    + "[ORCHESTRATOR ESCALATION] The Executor hit "
                                    + consecutiveFailures.get()
                                    + " consecutive tool/command failures. You are now back on the"
                                    + " Orchestrator Model. Diagnose the root cause from the tool"
                                    + " outputs above, revise the approach, and either invoke the"
                                    + " corrected step or explain the blocker clearly.\n"
                                    + "</system-reminder>");
            return next.apply(escalatedInput);
        }

        if (activePhase != Phase.EXECUTING
                || !requireOrchestratorReview
                || !hadExecutionToolsInTurn.get()
                || reviewCycles.get() >= MAX_REVIEW_CYCLES_PER_TURN) {
            return next.apply(input);
        }

        // In EXECUTING phase when review is enabled: stream non-text events (thinking, tool calls,
        // usage) immediately, while holding text block events until we know whether Executor is
        // continuing with tool calls (flush immediately) or attempting to finalize (hand off draft
        // to Orchestrator REVIEWING pass with a clean ReasoningContext).
        return Flux.defer(
                () -> {
                    List<AgentEvent> heldTextEvents = new ArrayList<>();
                    StringBuilder executorDraft = new StringBuilder();
                    AtomicBoolean sawToolCall = new AtomicBoolean(false);

                    Flux<AgentEvent> execStream =
                            next.apply(input)
                                    .concatMap(
                                            event -> {
                                                if (event instanceof ToolCallStartEvent) {
                                                    sawToolCall.set(true);
                                                    if (!heldTextEvents.isEmpty()) {
                                                        List<AgentEvent> flushed =
                                                                new ArrayList<>(heldTextEvents);
                                                        heldTextEvents.clear();
                                                        flushed.add(event);
                                                        return Flux.fromIterable(flushed);
                                                    }
                                                    return Flux.just(event);
                                                }
                                                if (!sawToolCall.get()
                                                        && (event instanceof TextBlockStartEvent
                                                                || event
                                                                        instanceof
                                                                        TextBlockDeltaEvent
                                                                || event
                                                                        instanceof
                                                                        TextBlockEndEvent)) {
                                                    if (event instanceof TextBlockDeltaEvent td
                                                            && td.getDelta() != null) {
                                                        executorDraft.append(td.getDelta());
                                                    }
                                                    heldTextEvents.add(event);
                                                    return Flux.empty();
                                                }
                                                return Flux.just(event);
                                            });

                    return Flux.concat(
                            execStream,
                            Flux.defer(
                                    () -> {
                                        if (sawToolCall.get()) {
                                            if (!heldTextEvents.isEmpty()) {
                                                List<AgentEvent> remaining =
                                                        new ArrayList<>(heldTextEvents);
                                                heldTextEvents.clear();
                                                return Flux.fromIterable(remaining);
                                            }
                                            return Flux.empty();
                                        }
                                        // Executor stopped calling tools -> hand off to
                                        // Orchestrator REVIEWING pass
                                        reviewCycles.incrementAndGet();
                                        phase.set(Phase.REVIEWING);
                                        LOGGER.log(
                                                Level.INFO,
                                                "IN_SESSION_PHASE_SWITCH: Executor concluded"
                                                        + " execution; switching to Orchestrator"
                                                        + " REVIEWING pass (cycle={0})",
                                                reviewCycles.get());
                                        String draftText = executorDraft.toString().trim();
                                        String reviewReminder =
                                                "<system-reminder>\n"
                                                        + "[ORCHESTRATOR REVIEW PHASE] The Executor"
                                                        + " completed its tool steps and drafted"
                                                        + " the following candidate response"
                                                        + " (not yet shown to the user):\n"
                                                        + "---\n"
                                                        + (draftText.isEmpty()
                                                                ? "(empty draft)"
                                                                : draftText)
                                                        + "\n---\n"
                                                        + "Verify correctness and completeness"
                                                        + " against the user request and observed"
                                                        + " tool outputs. If anything is missing"
                                                        + " or broken, invoke tools to remediate;"
                                                        + " otherwise output the final polished"
                                                        + " response to the user now.\n"
                                                        + "</system-reminder>";
                                        ReasoningInput reviewInput =
                                                appendSyntheticReminder(
                                                        input,
                                                        "orchestrator_review",
                                                        reviewReminder);
                                        return next.apply(reviewInput);
                                    }));
                });
    }

    @Override
    public Flux<AgentEvent> onModelCall(
            Agent agent,
            RuntimeContext ctx,
            ModelCallInput input,
            Function<ModelCallInput, Flux<AgentEvent>> next) {
        if (input == null) {
            return next.apply(null);
        }
        if (isPlanModeActive(agent, ctx)) {
            phase.set(Phase.PLANNING);
        }

        Phase activePhase = phase.get();
        boolean useExecutor = activePhase == Phase.EXECUTING;
        Model targetModel = useExecutor ? executorModel : orchestratorModel;
        String targetProvider = useExecutor ? executorProviderId : orchestratorProviderId;
        String targetModelId =
                resolveModelId(targetModel, useExecutor ? executorModelId : orchestratorModelId);
        String targetRole =
                useExecutor
                        ? ModelAttributionMiddleware.ROLE_EXECUTOR
                        : ModelAttributionMiddleware.ROLE_ORCHESTRATOR;

        String prevModel = lastUsedModelName.getAndSet(targetModelId);
        boolean switchedModel = prevModel != null && !prevModel.equals(targetModelId);
        List<Msg> outgoingMessages =
                switchedModel || useExecutor
                        ? sanitizeThinkingBlocks(input.messages())
                        : input.messages();

        ModelCallInput routedInput =
                new ModelCallInput(outgoingMessages, input.tools(), input.options(), targetModel);

        List<String> calledTools = new ArrayList<>();
        return next.apply(routedInput)
                .map(
                        event -> {
                            if (event instanceof ToolCallStartEvent tc) {
                                String name = tc.getToolCallName();
                                if (name != null && !name.isBlank() && !name.startsWith("__")) {
                                    calledTools.add(name);
                                }
                            } else if (event instanceof ModelCallEndEvent mce) {
                                mce.withMetadataEntry(
                                        ModelAttributionMiddleware.META_PROVIDER_ID,
                                        targetProvider);
                                mce.withMetadataEntry(
                                        ModelAttributionMiddleware.META_MODEL_ID, targetModelId);
                                mce.withMetadataEntry(
                                        ModelAttributionMiddleware.META_MODEL_ROLE, targetRole);
                                mce.withMetadataEntry(META_ORCHESTRATOR_PHASE, activePhase.name());
                            }
                            return event;
                        })
                .doOnComplete(
                        () -> updatePhaseAfterModelCall(activePhase, calledTools, agent, ctx));
    }

    @Override
    public Flux<AgentEvent> onActing(
            Agent agent,
            RuntimeContext ctx,
            ActingInput input,
            Function<ActingInput, Flux<AgentEvent>> next) {
        return next.apply(input)
                .doOnNext(
                        event -> {
                            if (event instanceof ToolResultTextDeltaEvent delta) {
                                String key = safeCallKey(delta.getToolCallId());
                                actingTextBuffers
                                        .computeIfAbsent(key, ignored -> new StringBuilder())
                                        .append(delta.getDelta() != null ? delta.getDelta() : "");
                            } else if (event instanceof ToolResultEndEvent end) {
                                String key = safeCallKey(end.getToolCallId());
                                StringBuilder buf = actingTextBuffers.remove(key);
                                String text = buf != null ? buf.toString() : "";
                                boolean failed = isToolFailure(end, text);
                                if (phase.get() == Phase.EXECUTING) {
                                    if (failed) {
                                        int streak = consecutiveFailures.incrementAndGet();
                                        if (streak >= maxConsecutiveFailures) {
                                            phase.set(Phase.ESCALATED);
                                            LOGGER.log(
                                                    Level.WARNING,
                                                    "IN_SESSION_PHASE_SWITCH: Executor reached {0}"
                                                            + " consecutive failures; escalating to"
                                                            + " Orchestrator Model",
                                                    streak);
                                        }
                                    } else {
                                        consecutiveFailures.set(0);
                                    }
                                } else if (!failed) {
                                    consecutiveFailures.set(0);
                                }
                            }
                        });
    }

    private void updatePhaseAfterModelCall(
            Phase activePhase, List<String> calledTools, Agent agent, RuntimeContext ctx) {
        if (isPlanModeActive(agent, ctx)) {
            phase.set(Phase.PLANNING);
            return;
        }
        boolean hasExecutionTool =
                calledTools.stream().anyMatch(name -> !isPlanOrDeliveryOnlyTool(name));
        if (hasExecutionTool) {
            hadExecutionToolsInTurn.set(true);
        }

        switch (activePhase) {
            case PLANNING, ESCALATED -> {
                if (hasExecutionTool) {
                    consecutiveFailures.set(0);
                    phase.set(Phase.EXECUTING);
                    LOGGER.log(
                            Level.FINE,
                            "IN_SESSION_PHASE_SWITCH: {0} -> EXECUTING (tools={1})",
                            new Object[] {activePhase, calledTools});
                }
            }
            case REVIEWING -> {
                if (hasExecutionTool) {
                    consecutiveFailures.set(0);
                    phase.set(Phase.EXECUTING);
                    LOGGER.log(
                            Level.FINE,
                            "IN_SESSION_PHASE_SWITCH: REVIEWING -> EXECUTING (remediation"
                                    + " tools={0})",
                            calledTools);
                } else {
                    phase.set(Phase.PLANNING);
                }
            }
            case EXECUTING -> {
                // Transitions out of EXECUTING are handled by onActing (ESCALATED) or onReasoning
                // (REVIEWING when tool calls cease).
            }
        }
    }

    /**
     * Strips heterogeneous {@link ThinkingBlock}s from historical messages without mutating the
     * underlying {@code AgentState} conversation buffer, preventing cross-model reasoning signature
     * HTTP 400 errors.
     */
    static List<Msg> sanitizeThinkingBlocks(List<Msg> messages) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        List<Msg> sanitized = new ArrayList<>(messages.size());
        for (Msg msg : messages) {
            if (msg == null || msg.getContent() == null || msg.getContent().isEmpty()) {
                sanitized.add(msg);
                continue;
            }
            boolean hasThinking = false;
            for (ContentBlock block : msg.getContent()) {
                if (block instanceof ThinkingBlock) {
                    hasThinking = true;
                    break;
                }
            }
            if (!hasThinking) {
                sanitized.add(msg);
                continue;
            }
            List<ContentBlock> kept = new ArrayList<>(msg.getContent().size());
            StringBuilder fallbackThinkingText = new StringBuilder();
            for (ContentBlock block : msg.getContent()) {
                if (block instanceof ThinkingBlock tb) {
                    if (tb.getThinking() != null && !tb.getThinking().isBlank()) {
                        if (!fallbackThinkingText.isEmpty()) {
                            fallbackThinkingText.append('\n');
                        }
                        fallbackThinkingText.append(tb.getThinking().trim());
                    }
                } else {
                    kept.add(block);
                }
            }
            if (kept.isEmpty()) {
                String summary = fallbackThinkingText.toString();
                if (summary.length() > 400) {
                    summary = summary.substring(0, 400) + "...";
                }
                kept.add(
                        TextBlock.builder()
                                .text(summary.isBlank() ? "(previous reasoning step)" : summary)
                                .build());
            }
            sanitized.add(msg.withContent(List.copyOf(kept)));
        }
        return List.copyOf(sanitized);
    }

    private static ReasoningInput appendSyntheticReminder(
            ReasoningInput input, String reminderKind, String reminderText) {
        List<Msg> augmented =
                new ArrayList<>(input.messages() != null ? input.messages() : List.of());
        augmented.add(
                Msg.builder()
                        .name("system")
                        .role(MsgRole.USER)
                        .content(TextBlock.builder().text(reminderText).build())
                        .metadata(
                                Map.of(
                                        Msg.METADATA_SYNTHETIC,
                                        true,
                                        Msg.METADATA_REMINDER_KIND,
                                        reminderKind))
                        .build());
        return new ReasoningInput(List.copyOf(augmented), input.tools(), input.options());
    }

    private static boolean isPlanModeActive(Agent agent, RuntimeContext ctx) {
        AgentState state = RuntimeContext.resolveAgentState(ctx, agent);
        return state != null
                && state.getPlanModeContext() != null
                && state.getPlanModeContext().isPlanActive();
    }

    private static boolean isPlanOrDeliveryOnlyTool(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return true;
        }
        String lower = toolName.toLowerCase(Locale.ROOT);
        return PLAN_ONLY_TOOLS.contains(lower) || "deliver_artifact".equals(lower);
    }

    private static boolean isToolFailure(ToolResultEndEvent end, String resultText) {
        if (end.getState() == ToolResultState.ERROR || end.getState() == ToolResultState.DENIED) {
            return true;
        }
        if (resultText != null && !resultText.isBlank()) {
            Matcher m = NON_ZERO_EXIT_CODE.matcher(resultText);
            if (m.find()) {
                return true;
            }
        }
        return false;
    }

    private static String resolveModelId(Model model, String fallback) {
        if (model != null && model.getModelName() != null && !model.getModelName().isBlank()) {
            return model.getModelName();
        }
        return fallback == null ? "" : fallback;
    }

    private static String safeCallKey(String toolCallId) {
        return toolCallId == null ? "" : toolCallId;
    }
}
