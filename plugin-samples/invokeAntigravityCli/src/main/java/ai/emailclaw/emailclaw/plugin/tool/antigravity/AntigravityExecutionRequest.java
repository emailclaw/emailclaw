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
import java.util.function.Consumer;

/**
 * Immutable parameter object encapsulating a single Antigravity CLI process invocation.
 *
 * @param cliPath Path or binary name of the Antigravity CLI (default {@code "agy"})
 * @param prompt The prompt passed to the CLI in headless print mode
 * @param workingDirectory The directory in which the process should execute
 * @param model Optional model override for the current CLI session ({@code --model})
 * @param effort Optional reasoning effort override ({@code --effort})
 * @param hardTimeoutSeconds Maximum wall-clock execution limit in seconds
 * @param idleTimeoutSeconds Maximum inactivity window in seconds without stream events
 * @param dangerouslySkipPermissions Whether to pass {@code --dangerously-skip-permissions}
 * @param extraArgs Optional additional command-line arguments
 * @param continueLastSession Whether to append {@code -c} when no conversation ID is supplied
 * @param conversation Optional conversation/session ID to resume via {@code --conversation}
 * @param onConversationIdDiscovered Optional callback invoked immediately when {@code conversation_id}
 *     is observed in the output stream
 */
public record AntigravityExecutionRequest(
        String cliPath,
        String prompt,
        Path workingDirectory,
        String model,
        String effort,
        int hardTimeoutSeconds,
        int idleTimeoutSeconds,
        boolean dangerouslySkipPermissions,
        String extraArgs,
        boolean continueLastSession,
        String conversation,
        Consumer<String> onConversationIdDiscovered) {}
