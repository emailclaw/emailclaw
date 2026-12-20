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
 * Controls how strictly the Orchestrator parent agent separates planning/review from tactical
 * workspace execution.
 */
public enum DelegationMode {
    /**
     * Model-decided delegation: Orchestrator retains mutating file/shell tools and decides via
     * prompt guidance when to delegate heavy work to Executor/Explorer subagents.
     */
    ADAPTIVE,
    /**
     * Recommended default (read-direct, mutate-via-Executor): Orchestrator answers simple Q&A and
     * performs lightweight read-only inspections directly, while mutating file/shell tools are
     * removed from the parent toolkit so all edits, builds, and command executions reliably route
     * through the fast Executor subagent across all model families.
     */
    STRICT;

    public static DelegationMode fromString(String raw, DelegationMode fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String normalized = raw.trim().toUpperCase(java.util.Locale.ROOT);
        for (DelegationMode mode : values()) {
            if (mode.name().equals(normalized)) {
                return mode;
            }
        }
        return fallback;
    }
}
