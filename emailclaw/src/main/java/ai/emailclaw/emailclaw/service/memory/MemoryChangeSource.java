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
package ai.emailclaw.emailclaw.service.memory;

/**
 * Subsystem originating a staged {@link MemoryChangeProposal}.
 */
public enum MemoryChangeSource {
    AGENT_TOOL("Agent Tool"),
    COMPACTION_SYNC("Compaction Sync"),
    DIALECTIC_SYNTHESIS("Honcho Dialectic"),
    MEMORY_CURATOR("Memory Curator");

    private final String displayLabel;

    MemoryChangeSource(String displayLabel) {
        this.displayLabel = displayLabel;
    }

    /** Returns a human-readable source label for UI and CLI rendering. */
    public String displayLabel() {
        return displayLabel;
    }
}
