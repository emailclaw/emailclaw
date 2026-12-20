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
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import reactor.core.publisher.Flux;

/**
 * Caps concurrent {@code agent_spawn} executions on the Orchestrator parent agent to protect
 * rate-limited or free-tier model providers from burst 429 storms.
 */
public final class ParallelExecutorGateMiddleware implements MiddlewareBase {

    private static final Logger LOGGER =
            Logger.getLogger(ParallelExecutorGateMiddleware.class.getName());
    private static final String AGENT_SPAWN_TOOL = "agent_spawn";

    private final Semaphore semaphore;
    private final int maxParallel;

    public ParallelExecutorGateMiddleware(int maxParallel) {
        this.maxParallel = Math.max(1, maxParallel);
        this.semaphore = new Semaphore(this.maxParallel, true);
    }

    @Override
    public int order() {
        return 80;
    }

    @Override
    public Flux<AgentEvent> onActing(
            Agent agent,
            RuntimeContext ctx,
            ActingInput input,
            Function<ActingInput, Flux<AgentEvent>> next) {
        boolean hasSpawn =
                input != null
                        && input.toolCalls() != null
                        && input.toolCalls().stream()
                                .anyMatch(
                                        tc -> tc != null && AGENT_SPAWN_TOOL.equals(tc.getName()));
        if (!hasSpawn) {
            return next.apply(input);
        }
        return Flux.defer(
                () -> {
                    try {
                        semaphore.acquire();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return Flux.error(e);
                    }
                    LOGGER.log(
                            Level.FINE,
                            "Acquired ParallelExecutorGate permit (maxParallel={0}, remaining={1})",
                            new Object[] {maxParallel, semaphore.availablePermits()});
                    return next.apply(input).doFinally(signal -> semaphore.release());
                });
    }
}
