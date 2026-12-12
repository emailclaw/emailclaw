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
package ai.emailclaw.emailclaw.plugin.tool.antigravity;

import java.nio.file.Path;

/**
 * Strategy interface for executing Google Antigravity CLI commands.
 *
 * <p>Enables clean abstraction and dependency injection (Pure DI) so that process execution
 * strategies can be tested or swapped without modifying core tool logic.
 */
@FunctionalInterface
public interface AntigravityProcessRunner {

    /**
     * Executes the Antigravity CLI process according to the specified {@link
     * AntigravityExecutionRequest}, supporting dual-layer timeouts (idle heartbeat and hard
     * wall-clock limit) and incremental {@code stream-json} parsing.
     *
     * @param request Immutable execution request specification
     * @return An immutable {@link AntigravityExecutionResult} capturing status, output, and
     *     resumable stream metadata
     */
    AntigravityExecutionResult execute(AntigravityExecutionRequest request);

    /**
     * Backward-compatible overload using the default idle timeout and no live discovery callback.
     *
     * @param cliPath Path or binary name of the Antigravity CLI (default 'agy')
     * @param prompt The effective prompt passed to the CLI in headless print mode
     * @param workingDirectory The directory in which the process should execute
     * @param model Optional model for the current CLI session ({@code --model})
     * @param effort Optional reasoning effort for the current CLI session ({@code --effort}:
     *     low|medium|high|xhigh|max)
     * @param timeoutSeconds Hard execution timeout limit in seconds
     * @param dangerouslySkipPermissions Whether to pass {@code --dangerously-skip-permissions}
     * @param extraArgs Optional additional CLI flags or arguments
     * @param continueLastSession Whether to resume the most recent conversation (-c / --continue)
     * @param conversation Optional conversation/session ID to resume via {@code --conversation}
     * @return An immutable {@link AntigravityExecutionResult} capturing the execution status and
     *     output
     */
    default AntigravityExecutionResult execute(
            String cliPath,
            String prompt,
            Path workingDirectory,
            String model,
            String effort,
            int timeoutSeconds,
            boolean dangerouslySkipPermissions,
            String extraArgs,
            boolean continueLastSession,
            String conversation) {
        return execute(
                new AntigravityExecutionRequest(
                        cliPath,
                        prompt,
                        workingDirectory,
                        model,
                        effort,
                        timeoutSeconds,
                        DefaultAntigravityProcessRunner.DEFAULT_IDLE_TIMEOUT_SECONDS,
                        dangerouslySkipPermissions,
                        extraArgs,
                        continueLastSession,
                        conversation,
                        null));
    }

    /**
     * Overload for backward compatibility without an explicit reasoning effort override.
     */
    default AntigravityExecutionResult execute(
            String cliPath,
            String prompt,
            Path workingDirectory,
            String model,
            int timeoutSeconds,
            boolean dangerouslySkipPermissions,
            String extraArgs,
            boolean continueLastSession,
            String conversation) {
        return execute(
                cliPath,
                prompt,
                workingDirectory,
                model,
                null,
                timeoutSeconds,
                dangerouslySkipPermissions,
                extraArgs,
                continueLastSession,
                conversation);
    }

    /**
     * Overload for backward compatibility without an explicit conversation ID.
     */
    default AntigravityExecutionResult execute(
            String cliPath,
            String prompt,
            Path workingDirectory,
            String model,
            int timeoutSeconds,
            boolean dangerouslySkipPermissions,
            String extraArgs,
            boolean continueLastSession) {
        return execute(
                cliPath,
                prompt,
                workingDirectory,
                model,
                timeoutSeconds,
                dangerouslySkipPermissions,
                extraArgs,
                continueLastSession,
                null);
    }

    /**
     * Overload for backward compatibility defaulting {@code continueLastSession} to {@code false}
     * for strict session isolation.
     */
    default AntigravityExecutionResult execute(
            String cliPath,
            String prompt,
            Path workingDirectory,
            String model,
            int timeoutSeconds,
            boolean dangerouslySkipPermissions,
            String extraArgs) {
        return execute(
                cliPath,
                prompt,
                workingDirectory,
                model,
                timeoutSeconds,
                dangerouslySkipPermissions,
                extraArgs,
                false,
                null);
    }
}
