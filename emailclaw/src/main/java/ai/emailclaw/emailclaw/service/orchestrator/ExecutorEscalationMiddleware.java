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
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import reactor.core.publisher.Flux;

/**
 * Friction & escalation guardrail for Executor subagents (aligned with Antigravity's 2-failure
 * re-plan trigger).
 *
 * <p>Tracks consecutive tool/build/test failures within a single Executor invocation. Once the
 * configured threshold is reached (default: 2), the next reasoning step strips available tools and
 * injects a {@code <system-reminder>} forcing the Executor to stop looping and return a structured
 * diagnostic report to the Orchestrator for re-planning.
 *
 * <p>When the Orchestrator revises the plan and follows up via {@code agent_send}, {@link
 * #onAgent} resets the per-invocation counters so the Executor can retry with the revised guidance
 * while preserving its conversation context and KV cache.
 */
public final class ExecutorEscalationMiddleware implements MiddlewareBase {

    private static final Logger LOGGER =
            Logger.getLogger(ExecutorEscalationMiddleware.class.getName());

    private static final Pattern NON_ZERO_EXIT_PATTERN =
            Pattern.compile(
                    "(?i)(?:exit\\s*code|exit\\s*status|returned\\s*code)\\s*[:=]\\s*([1-9]\\d*)");

    private final int maxConsecutiveFailures;
    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
    private final AtomicBoolean escalationTriggered = new AtomicBoolean(false);
    private final Map<String, StringBuilder> textBuffers = new ConcurrentHashMap<>();

    public ExecutorEscalationMiddleware(int maxConsecutiveFailures) {
        this.maxConsecutiveFailures = Math.max(1, maxConsecutiveFailures);
    }

    @Override
    public int order() {
        return 60;
    }

    @Override
    public Flux<AgentEvent> onAgent(
            Agent agent,
            RuntimeContext ctx,
            AgentInput input,
            Function<AgentInput, Flux<AgentEvent>> next) {
        // Reset per-invocation failure state on each new agent_spawn / agent_send turn
        consecutiveFailures.set(0);
        escalationTriggered.set(false);
        textBuffers.clear();
        return next.apply(input);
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
                                String callId =
                                        delta.getToolCallId() != null ? delta.getToolCallId() : "";
                                String chunk = delta.getDelta();
                                if (chunk != null && !chunk.isEmpty()) {
                                    StringBuilder buf =
                                            textBuffers.computeIfAbsent(
                                                    callId, ignored -> new StringBuilder());
                                    if (buf.length() < 8192) {
                                        buf.append(chunk);
                                    }
                                }
                            } else if (event instanceof ToolResultEndEvent end) {
                                String callId =
                                        end.getToolCallId() != null ? end.getToolCallId() : "";
                                StringBuilder output = textBuffers.remove(callId);
                                String outputText = output != null ? output.toString() : "";
                                boolean failed =
                                        end.getState() == ToolResultState.ERROR
                                                || end.getState() == ToolResultState.DENIED
                                                || looksLikeCommandOrBuildFailure(outputText);
                                if (failed) {
                                    int count = consecutiveFailures.incrementAndGet();
                                    if (count >= maxConsecutiveFailures) {
                                        escalationTriggered.set(true);
                                        LOGGER.log(
                                                Level.INFO,
                                                "Executor escalation triggered after {0}"
                                                        + " consecutive failure(s) on tool={1}",
                                                new Object[] {count, end.getToolCallName()});
                                    }
                                } else if (end.getState() == ToolResultState.SUCCESS) {
                                    consecutiveFailures.set(0);
                                }
                            }
                        });
    }

    @Override
    public Flux<AgentEvent> onReasoning(
            Agent agent,
            RuntimeContext ctx,
            ReasoningInput input,
            Function<ReasoningInput, Flux<AgentEvent>> next) {
        if (!escalationTriggered.get()) {
            return next.apply(input);
        }
        List<Msg> augmented =
                new ArrayList<>(input.messages() != null ? input.messages() : List.of());
        String reminder =
                "<system-reminder>\n"
                        + "ESCALATION TRIGGERED: You have encountered "
                        + consecutiveFailures.get()
                        + " consecutive tool/build/test failures (threshold: "
                        + maxConsecutiveFailures
                        + "). Tools have been paused for this turn so you MUST stop retrying and"
                        + " return a concise structured report to the Orchestrator with:\n"
                        + "1. Status: BLOCKED_NEEDS_REPLAN\n"
                        + "2. Steps already completed and modified files\n"
                        + "3. Exact failing command/tool and error output\n"
                        + "4. Suspected root cause and what architectural/plan adjustment is"
                        + " needed\n"
                        + "</system-reminder>";
        augmented.add(
                Msg.builder()
                        .name("system")
                        .role(MsgRole.USER)
                        .content(TextBlock.builder().text(reminder).build())
                        .build());
        return next.apply(new ReasoningInput(augmented, List.of(), input.options()));
    }

    static boolean looksLikeCommandOrBuildFailure(String outputText) {
        if (outputText == null || outputText.isBlank()) {
            return false;
        }
        Matcher matcher = NON_ZERO_EXIT_PATTERN.matcher(outputText);
        if (matcher.find()) {
            return true;
        }
        return outputText.contains("BUILD FAILURE")
                || outputText.contains("COMPILATION ERROR")
                || outputText.startsWith("Error:")
                || outputText.contains("\nError:");
    }
}
