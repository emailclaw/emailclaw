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
 * Immutable staged long-term memory mutation awaiting or recording human review.
 *
 * @param id unique UUIDv7 identifier
 * @param agentId owning agent identifier
 * @param projectId associated project identifier (empty string if not project-scoped)
 * @param sessionId originating conversation session ID (empty string if background)
 * @param memoryTier cognitive memory layer affected
 * @param source subsystem proposing the change
 * @param action mutation kind
 * @param targetKey key or logical filename (e.g., {@code MEMORY.md}, note key, or preference key)
 * @param summary concise human-readable summary of the change
 * @param rationale optional reasoning trace explaining why the change is proposed
 * @param beforeContent snapshot text before the proposed mutation
 * @param afterContent proposed snapshot text after the mutation (or final committed text)
 * @param payloadJson structured delta payload enabling conflict-safe batch replay on approval
 * @param status current review status
 * @param createdAt creation timestamp (epoch millis)
 * @param resolvedAt approval/rejection timestamp (epoch millis, 0 while pending)
 */
public record MemoryChangeProposal(
        String id,
        String agentId,
        String projectId,
        String sessionId,
        MemoryChangeTier memoryTier,
        MemoryChangeSource source,
        MemoryChangeAction action,
        String targetKey,
        String summary,
        String rationale,
        String beforeContent,
        String afterContent,
        String payloadJson,
        MemoryChangeStatus status,
        long createdAt,
        long resolvedAt) {

    public MemoryChangeProposal {
        if (id == null) {
            id = "";
        }
        if (agentId == null) {
            agentId = "";
        }
        if (projectId == null) {
            projectId = "";
        }
        if (sessionId == null) {
            sessionId = "";
        }
        if (memoryTier == null) {
            memoryTier = MemoryChangeTier.CURATED_MEMORY;
        }
        if (source == null) {
            source = MemoryChangeSource.AGENT_TOOL;
        }
        if (action == null) {
            action = MemoryChangeAction.ADD;
        }
        if (targetKey == null) {
            targetKey = "";
        }
        if (summary == null) {
            summary = "";
        }
        if (rationale == null) {
            rationale = "";
        }
        if (beforeContent == null) {
            beforeContent = "";
        }
        if (afterContent == null) {
            afterContent = "";
        }
        if (payloadJson == null || payloadJson.isBlank()) {
            payloadJson = "{}";
        }
        if (status == null) {
            status = MemoryChangeStatus.PENDING;
        }
    }

    /** Returns an 8-character short identifier suitable for CLI and inline tool messages. */
    public String shortId() {
        return id.length() <= 8 ? id : id.substring(0, 8);
    }
}
