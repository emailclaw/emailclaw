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
package ai.emailclaw.emailclaw.model;

/**
 * Runtime orchestration engine strategy used when {@link ModelExecutionMode#ORCHESTRATOR} is
 * active.
 */
public enum OrchestratorEngineStrategy {
    /**
     * Default & recommended engine: Parent runs Orchestrator Model and delegates tactical
     * execution and exploration to isolated leaf subagents running Executor Model via AgentScope
     * native {@code subagentFactory}. 100% cross-provider safe and KV-cache optimal.
     */
    SUBAGENT_DELEGATION,
    /**
     * Reserved for Phase 3: Single-session phase-based model switching via {@code
     * MiddlewareBase.onModelCall}. Automatically falls back to {@link #SUBAGENT_DELEGATION} when
     * providers/families are incompatible or when single-stream routing is not enabled.
     */
    IN_SESSION_PHASE_SWITCH;

    public static OrchestratorEngineStrategy fromString(
            String raw, OrchestratorEngineStrategy fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String normalized = raw.trim().toUpperCase(java.util.Locale.ROOT);
        for (OrchestratorEngineStrategy strategy : values()) {
            if (strategy.name().equals(normalized)) {
                return strategy;
            }
        }
        return fallback;
    }
}
