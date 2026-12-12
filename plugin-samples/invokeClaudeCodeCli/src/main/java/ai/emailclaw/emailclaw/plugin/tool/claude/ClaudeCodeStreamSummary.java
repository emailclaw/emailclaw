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
package ai.emailclaw.emailclaw.plugin.tool.claude;

/**
 * Immutable snapshot summarizing parsed {@code claude -p --output-format stream-json --verbose}
 * NDJSON events.
 *
 * @param conversationId Discovered Claude Code {@code session_id}, or {@code null} if unseen
 * @param terminalStatus Terminal {@code result} status ({@code SUCCESS} or {@code ERROR})
 * @param finalResponse Terminal {@code result.result} text if emitted
 * @param terminalError Terminal error message if emitted
 * @param finalResultJson Serialized JSON payload of the terminal {@code result} object
 * @param accumulatedText Incremental response text assembled from assistant/stream delta events
 * @param lastEventType Most recent NDJSON event type observed ({@code system}, {@code assistant},
 *     {@code user}, {@code stream_event}, {@code result})
 * @param lastStepType Most recent content block or subtype observed
 * @param lastStepState Most recent step state observed
 * @param lastToolName Most recent {@code tool_use} name observed
 * @param lastStepIndex Most recent turn/event sequence index observed, or {@code -1} if none
 * @param totalEvents Total number of NDJSON events parsed
 * @param toolCallCount Number of {@code tool_use} invocations observed during the run
 * @param lastStageSummary Human-readable summary of the latest execution stage
 */
public record ClaudeCodeStreamSummary(
        String conversationId,
        String terminalStatus,
        String finalResponse,
        String terminalError,
        String finalResultJson,
        String accumulatedText,
        String lastEventType,
        String lastStepType,
        String lastStepState,
        String lastToolName,
        int lastStepIndex,
        int totalEvents,
        int toolCallCount,
        String lastStageSummary) {}
