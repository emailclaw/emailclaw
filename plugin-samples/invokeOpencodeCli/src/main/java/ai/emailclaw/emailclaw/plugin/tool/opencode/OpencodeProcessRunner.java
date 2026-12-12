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
package ai.emailclaw.emailclaw.plugin.tool.opencode;

import java.nio.file.Path;

/**
 * Strategy interface for executing OpenCode CLI commands.
 *
 * <p>Enables clean abstraction and dependency injection (Pure DI) so that process execution
 * strategies can be tested or swapped without modifying core tool logic.
 */
@FunctionalInterface
public interface OpencodeProcessRunner {

    /**
     * Executes the OpenCode CLI process according to the structured {@link
     * OpencodeExecutionRequest}.
     *
     * @param request Full immutable execution specification
     * @return An immutable {@link OpencodeExecutionResult} capturing exit status, outputs, timeout
     *     classification, discovered session ID, and stream summary
     */
    OpencodeExecutionResult execute(OpencodeExecutionRequest request);

    /**
     * Backward-compatible convenience overload mapping legacy positional arguments to {@link
     * OpencodeExecutionRequest}.
     *
     * @param cliPath Path or binary name of the OpenCode CLI (default 'opencode')
     * @param prompt The message to run with OpenCode CLI
     * @param workingDirectory The directory in which the process should execute
     * @param model Optional model override parameter passed via {@code -m}
     * @param timeoutSeconds Execution hard timeout limit in seconds
     * @param extraArgs Optional additional CLI flags or arguments
     * @param continueLastSession Whether to continue the last active session (--continue)
     * @return An immutable {@link OpencodeExecutionResult} capturing the execution status and
     *     output
     */
    default OpencodeExecutionResult execute(
            String cliPath,
            String prompt,
            Path workingDirectory,
            String model,
            int timeoutSeconds,
            String extraArgs,
            boolean continueLastSession) {
        return execute(
                new OpencodeExecutionRequest(
                        cliPath,
                        prompt,
                        workingDirectory,
                        model,
                        null,
                        timeoutSeconds,
                        0,
                        extraArgs,
                        continueLastSession,
                        null,
                        null));
    }
}
