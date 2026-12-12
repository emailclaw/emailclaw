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
package ai.emailclaw.emailclaw.plugin.tool.codex;

/**
 * Immutable snapshot summarizing parsed {@code codex exec --json} JSONL events.
 *
 * @param conversationId Discovered Codex thread/session ID, or {@code null} if unseen
 * @param terminalStatus Terminal turn status (e.g. {@code SUCCESS}, {@code ERROR})
 * @param finalResponse Latest agent response message text if emitted
 * @param terminalError Terminal error message if emitted
 * @param finalResultJson Serialized JSON payload of the terminal completion/error event
 * @param accumulatedText Incremental response text assembled from {@code agent_message} items
 * @param lastEventType Most recent JSONL event type observed (e.g. {@code thread.started}, {@code
 *     item.completed}, {@code turn.completed})
 * @param lastStepType Most recent item type or turn phase observed
 * @param lastStepState Most recent item/turn state observed
 * @param lastToolName Most recent tool/command/action name observed
 * @param lastStepIndex Most recent turn/step index observed, or {@code -1} if none
 * @param totalEvents Total number of JSONL events parsed
 * @param toolCallCount Number of distinct tool/action items observed during the run
 * @param lastStageSummary Human-readable summary of the latest execution stage
 */
public record CodexStreamSummary(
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
