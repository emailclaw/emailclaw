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

import ai.emailclaw.emailclaw.service.ProjectService;
import ai.emailclaw.emailclaw.storage.sqlite.SqliteMemoryRepository;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;
import tools.jackson.databind.ObjectMapper;

/**
 * Memory service - provides a CRUD wrapper for structured memory, backed by SQLite.
 */
public class MemoryService {
    private static final Logger LOGGER = Logger.getLogger(MemoryService.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Hard character limit per warm-tier structured memory note. */
    public static final int MAX_NOTE_CONTENT_CHARS = 1200;

    /** Hard cap on active warm-tier notes per (agent, scope, project) bucket. */
    public static final int MAX_ACTIVE_NOTES_PER_SCOPE = 50;

    /**
     * Immutable result of a bounded warm-tier memory mutation.
     *
     * @param success whether the mutation succeeded
     * @param message descriptive outcome with quota guidance
     * @param activeCount resulting count of active notes in the scope
     * @param maxActiveCount configured cap for the scope
     */
    public record MemoryNoteMutationResult(
            boolean success, String message, int activeCount, int maxActiveCount) {}

    private final SqliteMemoryRepository memoryRepository;
    private final ProjectService projectService;
    private final MemoryChangeProposalQueue proposalQueue;

    public MemoryService(SqliteMemoryRepository memoryRepository, ProjectService projectService) {
        this(memoryRepository, projectService, null);
    }

    /**
     * Constructs a {@code MemoryService} with an optional review proposal queue via Pure DI.
     */
    public MemoryService(
            SqliteMemoryRepository memoryRepository,
            ProjectService projectService,
            MemoryChangeProposalQueue proposalQueue) {
        this.memoryRepository = memoryRepository;
        this.projectService = projectService;
        this.proposalQueue = proposalQueue;
        LOGGER.info("MemoryService initialization completed with SQLite backend");
    }

    public void saveMemoryNote(
            String agentId, String key, Object content, MemoryScope scope, String projectId) {
        try {
            String jsonStr;
            if (content instanceof String s) {
                jsonStr = s;
            } else {
                jsonStr = MAPPER.writeValueAsString(content);
            }
            memoryRepository.saveMemoryNote(agentId, key, jsonStr, scope, projectId);
            LOGGER.log(
                    Level.FINE,
                    "Memory saved in SQLite: agent={0}, key={1}, scope={2}, project={3}",
                    new Object[] {agentId, key, scope, projectId});
        } catch (Exception e) {
            LOGGER.log(
                    Level.WARNING, "Failed to save memory: agent=" + agentId + ", key=" + key, e);
        }
    }

    public <T> Optional<T> readMemoryNote(
            String agentId, String key, Class<T> type, MemoryScope scope, String projectId) {
        Optional<String> contentOpt =
                memoryRepository.readMemoryNote(agentId, key, scope, projectId);
        if (contentOpt.isEmpty()) {
            return Optional.empty();
        }
        String content = contentOpt.get();
        if (type == String.class) {
            @SuppressWarnings("unchecked")
            T cast = (T) content;
            return Optional.of(cast);
        }
        try {
            return Optional.of(MAPPER.readValue(content, type));
        } catch (Exception e) {
            LOGGER.log(
                    Level.WARNING, "Failed to read memory: agent=" + agentId + ", key=" + key, e);
            return Optional.empty();
        }
    }

    public List<String> listMemoryNotes(String agentId, MemoryScope scope, String projectId) {
        return memoryRepository.listMemoryNotes(agentId, scope, projectId);
    }

    public void deleteMemoryNote(String agentId, String key, MemoryScope scope, String projectId) {
        memoryRepository.deleteMemoryNote(agentId, key, scope, projectId);
    }

    /**
     * List memory entry keys marked as "proactive".
     */
    public List<String> listProactiveKeys(String agentId, MemoryScope scope, String projectId) {
        return memoryRepository.listProactiveKeys(agentId, scope, projectId);
    }

    /**
     * Saves a warm-tier note under hard character and note-count budgets.
     *
     * @param agentId agent identifier
     * @param key note key
     * @param content note content
     * @param scope memory scope
     * @param projectId project identifier
     * @return {@link MemoryNoteMutationResult} describing outcome and scope quota
     */
    public MemoryNoteMutationResult saveBoundedNote(
            String agentId, String key, String content, MemoryScope scope, String projectId) {
        if (agentId == null || agentId.isBlank() || key == null || key.isBlank()) {
            return new MemoryNoteMutationResult(
                    false, "Error: agentId and key are required.", 0, MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        if (content == null || content.isBlank()) {
            return new MemoryNoteMutationResult(
                    false,
                    "Error: content must not be empty.",
                    memoryRepository.countActiveNotes(agentId, scope, projectId),
                    MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        String cleanKey = key.trim();
        String normalized = content.strip();
        int currentCount = memoryRepository.countActiveNotes(agentId, scope, projectId);
        if (normalized.length() > MAX_NOTE_CONTENT_CHARS) {
            return new MemoryNoteMutationResult(
                    false,
                    "REJECTED: Note content exceeds hard character limit ("
                            + normalized.length()
                            + "/"
                            + MAX_NOTE_CONTENT_CHARS
                            + " chars). Compress into concise facts before saving.",
                    currentCount,
                    MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        Optional<String> existingOpt =
                memoryRepository.readMemoryNote(agentId, cleanKey, scope, projectId);
        boolean exists = existingOpt.isPresent();
        if (!exists && currentCount >= MAX_ACTIVE_NOTES_PER_SCOPE) {
            return new MemoryNoteMutationResult(
                    false,
                    "REJECTED: Active memory note capacity exceeded for scope "
                            + scope
                            + " ("
                            + currentCount
                            + "/"
                            + MAX_ACTIVE_NOTES_PER_SCOPE
                            + " notes). Remove or consolidate outdated notes using"
                            + " manage_memory(action=\"remove\", target=\"project_note\", ...)"
                            + " before adding new ones.",
                    currentCount,
                    MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        String before = existingOpt.orElse("");
        if (shouldStageReview(agentId) && !before.equals(normalized)) {
            MemoryChangeAction action =
                    exists ? MemoryChangeAction.REPLACE : MemoryChangeAction.ADD;
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("op", "SAVE");
            payload.put("scope", scope.name());
            payload.put("projectId", projectId != null ? projectId : "");
            payload.put("key", cleanKey);
            payload.put("content", normalized);
            MemoryChangeProposal proposal =
                    proposalQueue.stageProposal(
                            agentId,
                            projectId,
                            "",
                            MemoryChangeTier.PROJECT_NOTE,
                            MemoryChangeSource.AGENT_TOOL,
                            action,
                            cleanKey,
                            (exists ? "Update" : "Add") + " project note '" + cleanKey + "'",
                            "Agent proposed persisting a structured note in warm SQLite FTS5"
                                    + " memory.",
                            before,
                            normalized,
                            toJsonPayload(payload));
            return new MemoryNoteMutationResult(
                    true,
                    "Queued project note change '"
                            + cleanKey
                            + "' for user review (proposalId="
                            + proposal.shortId()
                            + ")."
                            + formatScopeQuotaSuffix(scope, currentCount),
                    currentCount,
                    MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        return saveBoundedNoteDirect(agentId, cleanKey, normalized, scope, projectId);
    }

    /**
     * Persists a bounded warm-tier note directly without entering review staging (used by internal
     * compaction checkpoints and approved proposal commits).
     */
    public MemoryNoteMutationResult saveBoundedNoteDirect(
            String agentId, String key, String content, MemoryScope scope, String projectId) {
        if (agentId == null || agentId.isBlank() || key == null || key.isBlank()) {
            return new MemoryNoteMutationResult(
                    false, "Error: agentId and key are required.", 0, MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        if (content == null || content.isBlank()) {
            return new MemoryNoteMutationResult(
                    false,
                    "Error: content must not be empty.",
                    memoryRepository.countActiveNotes(agentId, scope, projectId),
                    MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        String cleanKey = key.trim();
        String normalized = content.strip();
        int currentCount = memoryRepository.countActiveNotes(agentId, scope, projectId);
        if (normalized.length() > MAX_NOTE_CONTENT_CHARS) {
            return new MemoryNoteMutationResult(
                    false,
                    "REJECTED: Note content exceeds hard character limit ("
                            + normalized.length()
                            + "/"
                            + MAX_NOTE_CONTENT_CHARS
                            + " chars). Compress into concise facts before saving.",
                    currentCount,
                    MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        boolean exists =
                memoryRepository.readMemoryNote(agentId, cleanKey, scope, projectId).isPresent();
        if (!exists && currentCount >= MAX_ACTIVE_NOTES_PER_SCOPE) {
            return new MemoryNoteMutationResult(
                    false,
                    "REJECTED: Active memory note capacity exceeded for scope "
                            + scope
                            + " ("
                            + currentCount
                            + "/"
                            + MAX_ACTIVE_NOTES_PER_SCOPE
                            + " notes).",
                    currentCount,
                    MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        memoryRepository.saveMemoryNote(agentId, cleanKey, normalized, scope, projectId);
        int updatedCount = memoryRepository.countActiveNotes(agentId, scope, projectId);
        LOGGER.log(
                Level.INFO,
                "Saved bounded memory note: agent={0}, scope={1}, key={2}, count={3}/{4}",
                new Object[] {agentId, scope, cleanKey, updatedCount, MAX_ACTIVE_NOTES_PER_SCOPE});
        return new MemoryNoteMutationResult(
                true,
                "Saved note '" + cleanKey + "'." + formatScopeQuotaSuffix(scope, updatedCount),
                updatedCount,
                MAX_ACTIVE_NOTES_PER_SCOPE);
    }

    /**
     * Performs a unique substring replacement inside an existing warm-tier memory note under the
     * hard character budget.
     *
     * @param agentId agent identifier
     * @param key note key
     * @param oldText unique substring to replace
     * @param newText replacement text
     * @param scope memory scope
     * @param projectId project identifier
     * @return {@link MemoryNoteMutationResult} describing outcome and scope quota
     */
    public MemoryNoteMutationResult replaceInNote(
            String agentId,
            String key,
            String oldText,
            String newText,
            MemoryScope scope,
            String projectId) {
        if (agentId == null
                || agentId.isBlank()
                || key == null
                || key.isBlank()
                || oldText == null
                || oldText.isBlank()
                || newText == null
                || newText.isBlank()) {
            return new MemoryNoteMutationResult(
                    false,
                    "Error: key, oldText, and newText are all required for replace.",
                    0,
                    MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        String cleanKey = key.trim();
        int currentCount = memoryRepository.countActiveNotes(agentId, scope, projectId);
        Optional<String> existingOpt =
                memoryRepository.readMemoryNote(agentId, cleanKey, scope, projectId);
        if (existingOpt.isEmpty()) {
            return new MemoryNoteMutationResult(
                    false,
                    "No active memory note found for key '" + cleanKey + "'.",
                    currentCount,
                    MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        String existing = existingOpt.get();
        int matches = countOccurrences(existing, oldText);
        if (matches == 0) {
            return new MemoryNoteMutationResult(
                    false,
                    "Text to replace was not found in note '" + cleanKey + "'.",
                    currentCount,
                    MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        if (matches > 1) {
            return new MemoryNoteMutationResult(
                    false,
                    "Ambiguous match: '"
                            + oldText
                            + "' matched "
                            + matches
                            + " places in note '"
                            + cleanKey
                            + "'. Provide more context.",
                    currentCount,
                    MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        int idx = existing.indexOf(oldText);
        String updated =
                (existing.substring(0, idx)
                                + newText.strip()
                                + existing.substring(idx + oldText.length()))
                        .strip();
        if (updated.length() > MAX_NOTE_CONTENT_CHARS) {
            return new MemoryNoteMutationResult(
                    false,
                    "REJECTED: Replaced note exceeds hard character limit ("
                            + updated.length()
                            + "/"
                            + MAX_NOTE_CONTENT_CHARS
                            + " chars).",
                    currentCount,
                    MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        if (shouldStageReview(agentId) && !existing.equals(updated)) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("op", "REPLACE");
            payload.put("scope", scope.name());
            payload.put("projectId", projectId != null ? projectId : "");
            payload.put("key", cleanKey);
            payload.put("oldText", oldText);
            payload.put("content", newText.strip());
            MemoryChangeProposal proposal =
                    proposalQueue.stageProposal(
                            agentId,
                            projectId,
                            "",
                            MemoryChangeTier.PROJECT_NOTE,
                            MemoryChangeSource.AGENT_TOOL,
                            MemoryChangeAction.REPLACE,
                            cleanKey,
                            "Patch project note '" + cleanKey + "'",
                            "Agent proposed patching an existing structured note.",
                            existing,
                            updated,
                            toJsonPayload(payload));
            return new MemoryNoteMutationResult(
                    true,
                    "Queued project note patch '"
                            + cleanKey
                            + "' for user review (proposalId="
                            + proposal.shortId()
                            + ")."
                            + formatScopeQuotaSuffix(scope, currentCount),
                    currentCount,
                    MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        return replaceInNoteDirect(agentId, cleanKey, oldText, newText, scope, projectId);
    }

    /** Commits a unique substring replacement directly without entering review staging. */
    public MemoryNoteMutationResult replaceInNoteDirect(
            String agentId,
            String key,
            String oldText,
            String newText,
            MemoryScope scope,
            String projectId) {
        if (agentId == null
                || agentId.isBlank()
                || key == null
                || key.isBlank()
                || oldText == null
                || oldText.isBlank()
                || newText == null
                || newText.isBlank()) {
            return new MemoryNoteMutationResult(
                    false,
                    "Error: key, oldText, and newText are all required for replace.",
                    0,
                    MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        String cleanKey = key.trim();
        int currentCount = memoryRepository.countActiveNotes(agentId, scope, projectId);
        Optional<String> existingOpt =
                memoryRepository.readMemoryNote(agentId, cleanKey, scope, projectId);
        if (existingOpt.isEmpty()) {
            return new MemoryNoteMutationResult(
                    false,
                    "No active memory note found for key '" + cleanKey + "'.",
                    currentCount,
                    MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        String existing = existingOpt.get();
        int matches = countOccurrences(existing, oldText);
        if (matches != 1) {
            return new MemoryNoteMutationResult(
                    false,
                    matches == 0
                            ? "Text to replace was not found in note '" + cleanKey + "'."
                            : "Ambiguous match for '" + oldText + "' in note '" + cleanKey + "'.",
                    currentCount,
                    MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        int idx = existing.indexOf(oldText);
        String updated =
                (existing.substring(0, idx)
                                + newText.strip()
                                + existing.substring(idx + oldText.length()))
                        .strip();
        if (updated.length() > MAX_NOTE_CONTENT_CHARS) {
            return new MemoryNoteMutationResult(
                    false,
                    "REJECTED: Replaced note exceeds hard character limit ("
                            + updated.length()
                            + "/"
                            + MAX_NOTE_CONTENT_CHARS
                            + " chars).",
                    currentCount,
                    MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        memoryRepository.saveMemoryNote(agentId, cleanKey, updated, scope, projectId);
        LOGGER.log(
                Level.INFO,
                "Patched memory note in-place: agent={0}, scope={1}, key={2}",
                new Object[] {agentId, scope, cleanKey});
        return new MemoryNoteMutationResult(
                true,
                "Updated note '" + cleanKey + "'." + formatScopeQuotaSuffix(scope, currentCount),
                currentCount,
                MAX_ACTIVE_NOTES_PER_SCOPE);
    }

    /**
     * Deletes an active warm-tier memory note by key and reports updated scope capacity.
     *
     * @param agentId agent identifier
     * @param key note key
     * @param scope memory scope
     * @param projectId project identifier
     * @return {@link MemoryNoteMutationResult}
     */
    public MemoryNoteMutationResult removeBoundedNote(
            String agentId, String key, MemoryScope scope, String projectId) {
        if (agentId == null || agentId.isBlank() || key == null || key.isBlank()) {
            return new MemoryNoteMutationResult(
                    false, "Error: agentId and key are required.", 0, MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        String cleanKey = key.trim();
        Optional<String> existing =
                memoryRepository.readMemoryNote(agentId, cleanKey, scope, projectId);
        if (existing.isEmpty()) {
            int count = memoryRepository.countActiveNotes(agentId, scope, projectId);
            return new MemoryNoteMutationResult(
                    false,
                    "No active memory note found for key '" + cleanKey + "'.",
                    count,
                    MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        if (shouldStageReview(agentId)) {
            int count = memoryRepository.countActiveNotes(agentId, scope, projectId);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("op", "REMOVE");
            payload.put("scope", scope.name());
            payload.put("projectId", projectId != null ? projectId : "");
            payload.put("key", cleanKey);
            MemoryChangeProposal proposal =
                    proposalQueue.stageProposal(
                            agentId,
                            projectId,
                            "",
                            MemoryChangeTier.PROJECT_NOTE,
                            MemoryChangeSource.AGENT_TOOL,
                            MemoryChangeAction.REMOVE,
                            cleanKey,
                            "Remove project note '" + cleanKey + "'",
                            "Agent proposed removing a structured note from SQLite FTS5 memory.",
                            existing.get(),
                            "",
                            toJsonPayload(payload));
            return new MemoryNoteMutationResult(
                    true,
                    "Queued project note removal '"
                            + cleanKey
                            + "' for user review (proposalId="
                            + proposal.shortId()
                            + ")."
                            + formatScopeQuotaSuffix(scope, count),
                    count,
                    MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        return removeBoundedNoteDirect(agentId, cleanKey, scope, projectId);
    }

    /** Deletes an active warm-tier note directly without entering review staging. */
    public MemoryNoteMutationResult removeBoundedNoteDirect(
            String agentId, String key, MemoryScope scope, String projectId) {
        if (agentId == null || agentId.isBlank() || key == null || key.isBlank()) {
            return new MemoryNoteMutationResult(
                    false, "Error: agentId and key are required.", 0, MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        String cleanKey = key.trim();
        Optional<String> existing =
                memoryRepository.readMemoryNote(agentId, cleanKey, scope, projectId);
        if (existing.isEmpty()) {
            int count = memoryRepository.countActiveNotes(agentId, scope, projectId);
            return new MemoryNoteMutationResult(
                    false,
                    "No active memory note found for key '" + cleanKey + "'.",
                    count,
                    MAX_ACTIVE_NOTES_PER_SCOPE);
        }
        memoryRepository.deleteMemoryNote(agentId, cleanKey, scope, projectId);
        int updatedCount = memoryRepository.countActiveNotes(agentId, scope, projectId);
        LOGGER.log(
                Level.INFO,
                "Removed memory note: agent={0}, scope={1}, key={2}, remaining={3}",
                new Object[] {agentId, scope, cleanKey, updatedCount});
        return new MemoryNoteMutationResult(
                true,
                "Removed note '" + cleanKey + "'." + formatScopeQuotaSuffix(scope, updatedCount),
                updatedCount,
                MAX_ACTIVE_NOTES_PER_SCOPE);
    }

    /**
     * Lists active note records with access telemetry for an agent, scope, and project.
     *
     * @param agentId agent identifier
     * @param scope memory scope
     * @param projectId project identifier
     * @return list of {@link SqliteMemoryRepository.MemoryNoteRecord}
     */
    public List<SqliteMemoryRepository.MemoryNoteRecord> listActiveNoteRecords(
            String agentId, MemoryScope scope, String projectId) {
        return memoryRepository.listNoteRecords(agentId, scope, projectId);
    }

    private static String formatScopeQuotaSuffix(MemoryScope scope, int count) {
        int pct = (int) Math.round(count * 100.0 / MAX_ACTIVE_NOTES_PER_SCOPE);
        String warn =
                pct >= 80
                        ? " WARNING: Near note capacity — consider pruning outdated project notes."
                        : "";
        return String.format(
                " [Scope %s: %d/%d notes (%d%%)].%s",
                scope, count, MAX_ACTIVE_NOTES_PER_SCOPE, pct, warn);
    }

    private boolean shouldStageReview(String agentId) {
        return proposalQueue != null && proposalQueue.shouldRequireReview(agentId);
    }

    private static String toJsonPayload(Map<String, Object> payload) {
        try {
            return MAPPER.writeValueAsString(payload);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }
}
