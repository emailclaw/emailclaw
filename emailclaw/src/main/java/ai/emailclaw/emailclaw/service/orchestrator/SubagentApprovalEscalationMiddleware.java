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
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultStartEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionEngine;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolResultMessageBuilder;
import io.agentscope.core.tool.Toolkit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * HITL approval escalation middleware for Executor subagents operating under {@link
 * PermissionMode#DEFAULT} or {@link PermissionMode#ACCEPT_EDITS}.
 *
 * <p>Because local AgentScope subagents cannot natively suspend and resume parent-level interactive
 * approval flows (Desktop HITL dialogs or Email 4-digit confirmation codes), allowing a child
 * subagent to hit an unapproved {@code ASK} permission rule would leave the child stuck in {@code
 * PENDING_CONFIRM}. This middleware intercepts such guarded calls reactively inside {@link
 * #onActing}, returns a structured {@code [APPROVAL_REQUIRED]} tool result, and strips tools on the
 * next {@link #onReasoning} step so the Executor immediately escalates the exact action back to the
 * parent Orchestrator.
 *
 * <p>The Orchestrator then invokes that specific guarded action on the parent turn, triggering the
 * native HITL confirmation flow (and persisting any user-approved {@code ALLOW} rules via {@code
 * recordConfirmedPermissionRules} so subsequent Executor invocations inherit them automatically).
 */
public final class SubagentApprovalEscalationMiddleware implements MiddlewareBase {

    private static final Logger LOGGER =
            Logger.getLogger(SubagentApprovalEscalationMiddleware.class.getName());

    public static final String APPROVAL_REQUIRED_MARKER = "[APPROVAL_REQUIRED]";

    private static final int MAX_ARGS_SUMMARY_CHARS = 300;

    private final PermissionContextState permissionContext;
    private final Supplier<Toolkit> toolkitSupplier;
    private final AtomicBoolean approvalEscalated = new AtomicBoolean(false);

    public SubagentApprovalEscalationMiddleware(
            PermissionContextState permissionContext, Supplier<Toolkit> toolkitSupplier) {
        this.permissionContext = permissionContext;
        this.toolkitSupplier = toolkitSupplier;
    }

    @Override
    public int order() {
        return 70;
    }

    @Override
    public Flux<AgentEvent> onAgent(
            Agent agent,
            RuntimeContext ctx,
            AgentInput input,
            Function<AgentInput, Flux<AgentEvent>> next) {
        approvalEscalated.set(false);
        return next.apply(input);
    }

    @Override
    public Flux<AgentEvent> onActing(
            Agent agent,
            RuntimeContext ctx,
            ActingInput input,
            Function<ActingInput, Flux<AgentEvent>> next) {
        if (!requiresEscalationGuard()
                || input == null
                || input.toolCalls() == null
                || input.toolCalls().isEmpty()) {
            return next.apply(input);
        }

        PermissionEngine probeEngine = new PermissionEngine(permissionContext);
        Toolkit toolkit = toolkitSupplier != null ? toolkitSupplier.get() : null;

        return Flux.fromIterable(input.toolCalls())
                .concatMap(
                        call ->
                                shouldEscalateForApproval(call, probeEngine, toolkit)
                                        .map(escalate -> new EvaluatedCall(call, escalate)))
                .collectList()
                .flatMapMany(
                        evaluated -> {
                            List<ToolUseBlock> allowed = new ArrayList<>();
                            List<ToolUseBlock> escalated = new ArrayList<>();
                            for (EvaluatedCall ec : evaluated) {
                                if (ec.escalate()) {
                                    escalated.add(ec.call());
                                } else {
                                    allowed.add(ec.call());
                                }
                            }

                            if (escalated.isEmpty()) {
                                return next.apply(input);
                            }

                            approvalEscalated.set(true);
                            AgentState state = RuntimeContext.resolveAgentState(ctx, agent);
                            String replyId =
                                    state != null && state.getReplyId() != null
                                            ? state.getReplyId()
                                            : "";
                            String agentName =
                                    agent != null && agent.getName() != null
                                            ? agent.getName()
                                            : OrchestratorPromptBuilder.SUBAGENT_EXECUTOR;

                            Flux<AgentEvent> escalatedFlux =
                                    Flux.defer(
                                            () -> {
                                                List<AgentEvent> events = new ArrayList<>();
                                                for (ToolUseBlock call : escalated) {
                                                    String message = buildEscalationMessage(call);
                                                    LOGGER.log(
                                                            Level.INFO,
                                                            "Escalating guarded Executor tool call"
                                                                    + " for parent HITL approval:"
                                                                    + " tool={0}, mode={1}",
                                                            new Object[] {
                                                                call.getName(),
                                                                permissionContext.getMode()
                                                            });
                                                    ToolResultBlock result =
                                                            ToolResultBlock.text(message)
                                                                    .withIdAndName(
                                                                            call.getId(),
                                                                            call.getName())
                                                                    .withState(
                                                                            ToolResultState.DENIED);
                                                    if (state != null) {
                                                        Msg msg =
                                                                ToolResultMessageBuilder
                                                                        .buildToolResultMsg(
                                                                                result, call,
                                                                                agentName);
                                                        state.contextMutable().add(msg);
                                                    }
                                                    events.add(
                                                            new ToolResultStartEvent(
                                                                    replyId,
                                                                    call.getId(),
                                                                    call.getName()));
                                                    events.add(
                                                            new ToolResultTextDeltaEvent(
                                                                    replyId,
                                                                    call.getId(),
                                                                    call.getName(),
                                                                    message));
                                                    events.add(
                                                            new ToolResultEndEvent(
                                                                    replyId,
                                                                    call.getId(),
                                                                    call.getName(),
                                                                    ToolResultState.DENIED));
                                                }
                                                return Flux.fromIterable(events);
                                            });

                            if (allowed.isEmpty()) {
                                return escalatedFlux;
                            }
                            return Flux.concat(escalatedFlux, next.apply(new ActingInput(allowed)));
                        });
    }

    @Override
    public Flux<AgentEvent> onReasoning(
            Agent agent,
            RuntimeContext ctx,
            ReasoningInput input,
            Function<ReasoningInput, Flux<AgentEvent>> next) {
        if (!approvalEscalated.get()) {
            return next.apply(input);
        }
        List<Msg> augmented =
                new ArrayList<>(input.messages() != null ? input.messages() : List.of());
        String reminder =
                "<system-reminder>\n"
                        + APPROVAL_REQUIRED_MARKER
                        + " One or more tool calls require explicit user approval under"
                        + " PermissionMode="
                        + permissionContext.getMode()
                        + ". Tools are paused for this turn. Immediately return a concise report to"
                        + " the Orchestrator containing: (1) completed work so far, and (2) the"
                        + " exact guarded tool name and arguments that require parent-level user"
                        + " confirmation.\n"
                        + "</system-reminder>";
        augmented.add(
                Msg.builder()
                        .name("system")
                        .role(MsgRole.USER)
                        .content(TextBlock.builder().text(reminder).build())
                        .build());
        return next.apply(new ReasoningInput(augmented, List.of(), input.options()));
    }

    private boolean requiresEscalationGuard() {
        if (permissionContext == null) {
            return false;
        }
        PermissionMode mode = permissionContext.getMode();
        return mode == PermissionMode.DEFAULT || mode == PermissionMode.ACCEPT_EDITS;
    }

    private Mono<Boolean> shouldEscalateForApproval(
            ToolUseBlock call, PermissionEngine probeEngine, Toolkit toolkit) {
        if (call == null || call.getName() == null || call.getName().isBlank()) {
            return Mono.just(false);
        }
        if (call.getState() == ToolCallState.ALLOWED) {
            return Mono.just(false);
        }

        Map<String, Object> input = call.getInput() != null ? call.getInput() : Map.of();
        AgentTool tool = toolkit != null ? toolkit.getTool(call.getName()) : null;
        if (tool instanceof ToolBase tb) {
            if (!permissionContext.isTrivial()) {
                return probeEngine
                        .checkPermission(tb, input)
                        .map(
                                decision ->
                                        decision != null
                                                && decision.getBehavior() == PermissionBehavior.ASK)
                        .defaultIfEmpty(false);
            }
            return tb.checkPermissions(input, permissionContext)
                    .map(
                            decision ->
                                    decision != null
                                            && decision.getBehavior() == PermissionBehavior.ASK)
                    .defaultIfEmpty(false);
        }

        // Fallback rule inspection when tool is not a ToolBase (e.g. @Tool-annotated methods or
        // unit test harnesses without a bound Toolkit)
        String toolName = call.getName();
        if (hasUnconditionalRule(permissionContext.getDenyRules(), toolName)) {
            return Mono.just(false);
        }
        if (hasUnconditionalRule(permissionContext.getAllowRules(), toolName)) {
            return Mono.just(false);
        }
        return Mono.just(hasAnyRule(permissionContext.getAskRules(), toolName));
    }

    private static boolean hasUnconditionalRule(
            Map<String, List<PermissionRule>> rulesMap, String toolName) {
        if (rulesMap == null || toolName == null) {
            return false;
        }
        List<PermissionRule> rules = rulesMap.get(toolName);
        if (rules == null || rules.isEmpty()) {
            return false;
        }
        return rules.stream()
                .anyMatch(r -> r != null && (r.ruleContent() == null || r.ruleContent().isBlank()));
    }

    private static boolean hasAnyRule(Map<String, List<PermissionRule>> rulesMap, String toolName) {
        if (rulesMap == null || toolName == null) {
            return false;
        }
        List<PermissionRule> rules = rulesMap.get(toolName);
        return rules != null && !rules.isEmpty();
    }

    private String buildEscalationMessage(ToolUseBlock call) {
        String argsSummary = summarizeInput(call.getInput());
        return APPROVAL_REQUIRED_MARKER
                + " Tool '"
                + call.getName()
                + "' with arguments "
                + argsSummary
                + " requires user confirmation under PermissionMode="
                + permissionContext.getMode()
                + ". Stop and return this exact action to the Orchestrator so it can invoke the"
                + " guarded tool on the parent turn and request user approval (Desktop dialog or"
                + " Email 4-digit confirmation code).";
    }

    private static String summarizeInput(Map<String, Object> input) {
        if (input == null || input.isEmpty()) {
            return "{}";
        }
        String raw = input.toString();
        if (raw.length() <= MAX_ARGS_SUMMARY_CHARS) {
            return raw;
        }
        return raw.substring(0, MAX_ARGS_SUMMARY_CHARS) + "... (truncated)";
    }

    private record EvaluatedCall(ToolUseBlock call, boolean escalate) {}
}
