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
package ai.emailclaw.emailclaw.service.memory;

import ai.emailclaw.emailclaw.service.ToolRuntimeContext;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import reactor.core.publisher.Flux;

/**
 * Prompt-cache-safe proactive memory recall middleware.
 *
 * <p>Instead of mutating the {@code MsgRole.SYSTEM} prefix on every turn (which destroys LLM KV
 * Prompt Caches), general long-term memory ({@code MEMORY.md}, {@code USER.md}, {@code PROFILE.md})
 * is injected as a frozen session snapshot during agent construction. This middleware only checks
 * for explicit {@code proactive_*} memory reminders and appends new updates at the tail of the
 * message list so the conversation prefix stays immutable.
 */
public class MemoryRecallMiddleware implements MiddlewareBase {
    private static final Logger LOGGER = Logger.getLogger(MemoryRecallMiddleware.class.getName());

    private static final int MAX_PROACTIVE_HINTS = 5;

    private final MemoryService memoryService;
    private final ToolRuntimeContext toolRuntimeContext;

    private final ConcurrentHashMap<String, String> hintCache = new ConcurrentHashMap<>();

    public MemoryRecallMiddleware(
            MemoryService memoryService, ToolRuntimeContext toolRuntimeContext) {
        this.memoryService = memoryService;
        this.toolRuntimeContext = toolRuntimeContext;
        LOGGER.info("MemoryRecallMiddleware initialization completed (prompt-cache-safe mode)");
    }

    @Override
    public int order() {
        return 90;
    }

    @Override
    public Flux<AgentEvent> onReasoning(
            Agent agent,
            RuntimeContext ctx,
            ReasoningInput input,
            Function<ReasoningInput, Flux<AgentEvent>> next) {
        try {
            String agentId = agent.getAgentId();
            if (agentId == null || agentId.isBlank()) {
                return next.apply(input);
            }

            String sessionId =
                    (ctx != null && ctx.getSessionId() != null && !ctx.getSessionId().isBlank())
                            ? ctx.getSessionId()
                            : "default";
            String projectId = toolRuntimeContext.currentProject().getId();
            StringBuilder hintText = new StringBuilder();
            hintText.append("Proactive memory reminders:\n");

            int count = 0;
            for (MemoryScope scope : MemoryScope.values()) {
                List<String> proactiveKeys =
                        memoryService.listProactiveKeys(agentId, scope, projectId);
                for (String key : proactiveKeys) {
                    if (count >= MAX_PROACTIVE_HINTS) {
                        break;
                    }
                    String cacheKey = sessionId + "|" + projectId + "|" + scope.name() + ":" + key;
                    var opt =
                            memoryService.readMemoryNote(
                                    agentId, key, String.class, scope, projectId);
                    if (opt.isPresent()) {
                        String current = opt.get();
                        String cached = hintCache.get(cacheKey);
                        if (!current.equals(cached)) {
                            hintCache.put(cacheKey, current);
                            hintText.append("- [")
                                    .append(scope.name())
                                    .append("] ")
                                    .append(key)
                                    .append(": ")
                                    .append(current)
                                    .append("\n");
                            count++;
                        }
                    }
                }
            }

            if (count == 0) {
                return next.apply(input);
            }

            // Append proactive reminder as a synthetic USER TextBlock message at tail (matching
            // AgentScope's TaskReminderMiddleware pattern) so index-0 SYSTEM + prefix remain intact
            // for KV Prompt Cache hits.
            String wrappedHint =
                    "<system-reminder>\n"
                            + hintText.toString().stripTrailing()
                            + "\n</system-reminder>";
            Msg hintMsg =
                    Msg.builder()
                            .role(MsgRole.USER)
                            .name("system")
                            .content(TextBlock.builder().text(wrappedHint).build())
                            .metadata(
                                    Map.of(
                                            Msg.METADATA_SYNTHETIC,
                                            true,
                                            Msg.METADATA_REMINDER_KIND,
                                            "proactive_memory"))
                            .build();
            List<Msg> newMessages = new ArrayList<>(input.messages());
            newMessages.add(hintMsg);
            ReasoningInput newInput =
                    new ReasoningInput(newMessages, input.tools(), input.options());
            LOGGER.log(
                    Level.FINE,
                    "Proactive memory hints appended at tail: agentId={0}, session={1}, count={2}",
                    new Object[] {agentId, sessionId, count});
            return next.apply(newInput);
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Memory recall injection exception (skipped)", e);
            return next.apply(input);
        }
    }
}
