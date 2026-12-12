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

import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * Immutable parameter object encapsulating a single Codex CLI process invocation.
 *
 * @param cliPath Path or binary name of the Codex CLI (default {@code "codex"})
 * @param prompt The prompt passed to {@code codex exec}
 * @param workingDirectory The directory in which the process should execute
 * @param model Optional model override ({@code -m})
 * @param effort Optional reasoning effort override ({@code -c model_reasoning_effort="<effort>"})
 * @param sandbox Optional sandbox mode ({@code -s})
 * @param hardTimeoutSeconds Maximum wall-clock execution limit in seconds
 * @param idleTimeoutSeconds Maximum inactivity window in seconds without JSONL events
 * @param extraArgs Optional additional command-line arguments
 * @param continueLastSession Whether to pass {@code resume --last} when no thread ID is supplied
 * @param conversation Optional Codex thread/session ID to resume via {@code codex exec resume}
 * @param onConversationIdDiscovered Optional callback invoked immediately when {@code thread_id} is
 *     observed in the output stream
 */
public record CodexExecutionRequest(
        String cliPath,
        String prompt,
        Path workingDirectory,
        String model,
        String effort,
        String sandbox,
        int hardTimeoutSeconds,
        int idleTimeoutSeconds,
        String extraArgs,
        boolean continueLastSession,
        String conversation,
        Consumer<String> onConversationIdDiscovered) {}
