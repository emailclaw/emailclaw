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

import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * Immutable parameter object encapsulating a single Claude Code CLI process invocation.
 *
 * @param cliPath Path or binary name of the Claude Code CLI (default {@code "claude"})
 * @param prompt The prompt passed to {@code claude -p}
 * @param workingDirectory The directory in which the process should execute
 * @param model Optional model override ({@code --model})
 * @param effort Optional effort level override ({@code --effort})
 * @param permissionMode Optional permission mode ({@code --permission-mode})
 * @param hardTimeoutSeconds Maximum wall-clock execution limit in seconds
 * @param idleTimeoutSeconds Maximum inactivity window in seconds without stream events
 * @param extraArgs Optional additional command-line arguments
 * @param continueLastSession Whether to pass {@code -c} when no session ID is supplied
 * @param conversation Optional Claude Code session ID or name to resume via {@code --resume}
 * @param onConversationIdDiscovered Optional callback invoked immediately when {@code session_id}
 *     is observed in the output stream
 */
public record ClaudeCodeExecutionRequest(
        String cliPath,
        String prompt,
        Path workingDirectory,
        String model,
        String effort,
        String permissionMode,
        int hardTimeoutSeconds,
        int idleTimeoutSeconds,
        String extraArgs,
        boolean continueLastSession,
        String conversation,
        Consumer<String> onConversationIdDiscovered) {}
