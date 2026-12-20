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
 * Execution mode determining whether an agent, session, or single invocation runs with a single
 * model or dual-model Orchestrator-Executor orchestration.
 */
public enum ModelExecutionMode {
    /** Inherit mode from the next lower precedence level (Session -> Agent -> Global). */
    INHERIT,
    /** Classic single-model direct execution. */
    SINGLE,
    /** Dual-model Orchestrator (Planner/Reviewer) + Executor (Worker) execution. */
    ORCHESTRATOR;

    /**
     * Parses a persisted mode name safely, returning {@code fallback} if null, blank, or unknown.
     *
     * @param raw persisted mode string
     * @param fallback default value when parsing fails
     * @return resolved {@link ModelExecutionMode}
     */
    public static ModelExecutionMode fromString(String raw, ModelExecutionMode fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String normalized = raw.trim().toUpperCase(java.util.Locale.ROOT);
        for (ModelExecutionMode mode : values()) {
            if (mode.name().equals(normalized)) {
                return mode;
            }
        }
        return fallback;
    }
}
