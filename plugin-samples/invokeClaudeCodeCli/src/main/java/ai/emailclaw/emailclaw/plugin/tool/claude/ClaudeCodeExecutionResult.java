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
 * Immutable execution result produced by {@link ClaudeCodeProcessRunner}.
 *
 * @param exitCode Subprocess exit code (0 for success, -1 on timeout or spawn failure)
 * @param stdout Standard output captured from the CLI
 * @param stderr Standard error output captured from the CLI
 * @param timedOut Whether the process timed out and was terminated
 * @param success Whether the execution completed cleanly without errors
 * @param error Descriptive error message if execution failed, or null on success
 * @param timeoutReason Classification of timeout cause ({@link ClaudeCodeTimeoutReason#NONE} when
 *     not timed out)
 * @param conversationId Captured Claude Code CLI {@code session_id}, if discovered
 * @param lastStageSummary Human-readable summary of the last observed stream stage, if available
 * @param streamSummary Full parsed stream summary, or {@code null} if unavailable
 */
public record ClaudeCodeExecutionResult(
        int exitCode,
        String stdout,
        String stderr,
        boolean timedOut,
        boolean success,
        String error,
        ClaudeCodeTimeoutReason timeoutReason,
        String conversationId,
        String lastStageSummary,
        ClaudeCodeStreamSummary streamSummary) {

    /**
     * Backward-compatible constructor omitting stream-json diagnostic fields.
     */
    public ClaudeCodeExecutionResult(
            int exitCode,
            String stdout,
            String stderr,
            boolean timedOut,
            boolean success,
            String error) {
        this(
                exitCode,
                stdout,
                stderr,
                timedOut,
                success,
                error,
                timedOut ? ClaudeCodeTimeoutReason.HARD_TIMEOUT : ClaudeCodeTimeoutReason.NONE,
                null,
                null,
                null);
    }
}
