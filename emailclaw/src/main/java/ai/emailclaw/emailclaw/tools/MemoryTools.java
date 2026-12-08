/*
 * The MIT License (MIT)
 * Copyright © 2026 the original author or authors
 */
package ai.emailclaw.emailclaw.tools;

import ai.emailclaw.emailclaw.service.memory.CuratedMemoryStore;
import ai.emailclaw.emailclaw.service.memory.DialecticUserModelingService;
import ai.emailclaw.emailclaw.service.memory.MemoryScope;
import ai.emailclaw.emailclaw.service.memory.MemoryService;
import ai.emailclaw.emailclaw.storage.sqlite.SqliteMemoryRepository;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.util.List;
import java.util.Locale;
import java.util.logging.Level;

/**
 * Tools for the Agent to autonomously curate, compress, replace, and prune three-tier memory under
 * hard cognitive budgets (Layer 2 Hot {@code MEMORY.md}, Layer 2 Warm SQLite {@code memory_notes},
 * and Layer 3 User Model {@code USER.md}).
 */
public class MemoryTools extends BaseEmailclawTool {

    public MemoryTools() {}

    /**
     * Autonomous memory curation tool supporting {@code add}, {@code replace}, {@code remove}, and
     * {@code list} operations across the three-tier cognitive memory architecture.
     *
     * @param action operation to perform: {@code add}, {@code replace}, {@code remove}, or {@code
     *     list}
     * @param target memory layer target: {@code curated} (default {@code MEMORY.md}), {@code
     *     project_note} (SQLite project note), or {@code user_preference} (Layer 3 {@code USER.md})
     * @param key note or preference identifier key (required for {@code project_note} mutations)
     * @param content fact text for {@code add} or replacement text for {@code replace}
     * @param oldText unique substring identifying the entry or text to replace/remove
     * @return operation outcome with live budget telemetry
     */
    @Tool(
            name = BuiltInToolNames.MANAGE_MEMORY,
            description =
                    "Autonomously curate persistent memory across three tiers under hard character"
                            + " budgets: 'curated' (MEMORY.md hot facts), 'project_note' (SQLite"
                            + " project notes), or 'user_preference' (Layer 3 USER.md). Supports"
                            + " action='add' | 'replace' | 'remove' | 'list'. When capacity is"
                            + " full, use 'remove' or 'replace' to eliminate stale facts.")
    public String manageMemory(
            @ToolParam(
                            name = "action",
                            description = "Operation: 'add', 'replace', 'remove', or 'list'")
                    String action,
            @ToolParam(
                            name = "target",
                            description =
                                    "Target tier: 'curated' (default, MEMORY.md), 'project_note',"
                                            + " or 'user_preference'",
                            required = false)
                    String target,
            @ToolParam(
                            name = "key",
                            description =
                                    "Unique snake_case key for 'project_note' or"
                                            + " 'user_preference'",
                            required = false)
                    String key,
            @ToolParam(
                            name = "content",
                            description =
                                    "New fact content for 'add' or replacement text for"
                                            + " 'replace'",
                            required = false)
                    String content,
            @ToolParam(
                            name = "oldText",
                            description =
                                    "Unique substring identifying an entry to 'replace' or"
                                            + " 'remove'",
                            required = false)
                    String oldText) {

        String guard = checkGuard(BuiltInToolNames.MANAGE_MEMORY, null);
        if (guard != null) {
            return guard;
        }
        if (action == null || action.isBlank()) {
            return "Error: 'action' is required ('add', 'replace', 'remove', or 'list').";
        }
        String normalizedAction = action.trim().toLowerCase(Locale.ROOT);
        String normalizedTarget =
                (target == null || target.isBlank())
                        ? "curated"
                        : target.trim().toLowerCase(Locale.ROOT);

        String agentId = context.currentAgent.getId();
        String projectId = context.currentProject().getId();

        return switch (normalizedTarget) {
            case "curated" -> handleCuratedTarget(agentId, normalizedAction, key, content, oldText);
            case "project_note" ->
                    handleProjectNoteTarget(
                            agentId, projectId, normalizedAction, key, content, oldText);
            case "user_preference" ->
                    handleUserPreferenceTarget(agentId, normalizedAction, key, content, oldText);
            default ->
                    "Error: Unknown target '"
                            + target
                            + "'. Valid targets are 'curated', 'project_note', 'user_preference'.";
        };
    }

    @Tool(
            name = BuiltInToolNames.SAVE_GLOBAL_PREFERENCE,
            description =
                    "【CRITICAL】Use this tool to save user preferences, language settings, global"
                            + " coding styles, or any traits about the user into the Layer 3"
                            + " Dialectic User Model (USER.md) across ALL projects. Do NOT use"
                            + " this for project-specific architecture or temporary bugs.")
    public String saveGlobalPreference(
            @ToolParam(
                            name = "key",
                            description =
                                    "A short unique snake_case string identifying the preference"
                                            + " (e.g. 'coding_style', 'language_pref')")
                    String key,
            @ToolParam(name = "content", description = "The preference statement to remember")
                    String content) {

        String guard = checkGuard(BuiltInToolNames.SAVE_GLOBAL_PREFERENCE, null);
        if (guard != null) {
            return guard;
        }

        try {
            String agentId = context.currentAgent.getId();
            DialecticUserModelingService dialectic = context.getDialecticUserModelingService();
            if (dialectic != null) {
                DialecticUserModelingService.DialecticClaimMutationResult res =
                        dialectic.recordExplicitUserPreference(
                                agentId, key, content, context.getActiveSessionId());
                LOGGER.log(
                        Level.INFO,
                        "Routed global preference to Layer 3 User Model for {0}: {1}",
                        new Object[] {agentId, key});
                return res.message();
            }
            String projectId = context.currentProject().getId();
            return context.getMemoryService()
                    .saveBoundedNote(agentId, key, content, MemoryScope.GLOBAL, projectId)
                    .message();
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to save global preference", e);
            return "Error saving global preference: " + e.getMessage();
        }
    }

    @Tool(
            name = BuiltInToolNames.SAVE_PROJECT_MEMORY,
            description =
                    "Use this tool to record project-scoped architecture, dependencies, or"
                            + " technical facts in warm SQLite FTS5 storage (enforces hard char"
                            + " and note limits).")
    public String saveProjectMemory(
            @ToolParam(
                            name = "key",
                            description =
                                    "A short unique snake_case string identifying the memory (e.g."
                                            + " 'architecture', 'active_bugs')")
                    String key,
            @ToolParam(name = "content", description = "The concise project fact to remember")
                    String content) {

        String guard = checkGuard(BuiltInToolNames.SAVE_PROJECT_MEMORY, null);
        if (guard != null) {
            return guard;
        }

        try {
            String agentId = context.currentAgent.getId();
            String projectId = context.currentProject().getId();
            MemoryService.MemoryNoteMutationResult res =
                    context.getMemoryService()
                            .saveBoundedNote(agentId, key, content, MemoryScope.PROJECT, projectId);
            LOGGER.log(
                    Level.INFO,
                    "Saved project memory for {0}: {1} (success={2})",
                    new Object[] {agentId, key, res.success()});
            return res.message();
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to save project memory", e);
            return "Error saving project memory: " + e.getMessage();
        }
    }

    private String handleCuratedTarget(
            String agentId, String action, String key, String content, String oldText) {
        CuratedMemoryStore store = context.getCuratedMemoryStore();
        if (store == null) {
            return "Error: CuratedMemoryStore is unavailable in this runtime context.";
        }
        String removeSelector = (oldText != null && !oldText.isBlank()) ? oldText : key;
        return switch (action) {
            case "add" -> store.addEntry(agentId, content).message();
            case "replace" -> store.replaceEntry(agentId, oldText, content).message();
            case "remove" -> store.removeEntry(agentId, removeSelector).message();
            case "list" -> formatCuratedList(store, agentId);
            default ->
                    "Error: Unsupported action '"
                            + action
                            + "'. Valid actions are 'add', 'replace', 'remove', 'list'.";
        };
    }

    private String handleProjectNoteTarget(
            String agentId,
            String projectId,
            String action,
            String key,
            String content,
            String oldText) {
        MemoryService memoryService = context.getMemoryService();
        if (memoryService == null) {
            return "Error: MemoryService is unavailable in this runtime context.";
        }
        return switch (action) {
            case "add" ->
                    memoryService
                            .saveBoundedNote(agentId, key, content, MemoryScope.PROJECT, projectId)
                            .message();
            case "replace" ->
                    memoryService
                            .replaceInNote(
                                    agentId, key, oldText, content, MemoryScope.PROJECT, projectId)
                            .message();
            case "remove" ->
                    memoryService
                            .removeBoundedNote(agentId, key, MemoryScope.PROJECT, projectId)
                            .message();
            case "list" -> formatProjectNotesList(memoryService, agentId, projectId);
            default ->
                    "Error: Unsupported action '"
                            + action
                            + "'. Valid actions are 'add', 'replace', 'remove', 'list'.";
        };
    }

    private String handleUserPreferenceTarget(
            String agentId, String action, String key, String content, String oldText) {
        DialecticUserModelingService dialectic = context.getDialecticUserModelingService();
        if (dialectic == null) {
            return "Error: DialecticUserModelingService is unavailable in this runtime context.";
        }
        String effectiveKey = (key != null && !key.isBlank()) ? key : oldText;
        return switch (action) {
            case "add", "replace" ->
                    dialectic
                            .recordExplicitUserPreference(
                                    agentId, effectiveKey, content, context.getActiveSessionId())
                            .message();
            case "remove" ->
                    dialectic.removeExplicitUserPreference(agentId, effectiveKey).message();
            case "list" -> formatUserPreferencesList(dialectic, agentId);
            default ->
                    "Error: Unsupported action '"
                            + action
                            + "'. Valid actions are 'add', 'replace', 'remove', 'list'.";
        };
    }

    private static String formatCuratedList(CuratedMemoryStore store, String agentId) {
        CuratedMemoryStore.MemoryBudgetStatus budget = store.getBudgetStatus(agentId);
        List<String> entries = store.listEntries(agentId);
        StringBuilder sb = new StringBuilder();
        sb.append(
                String.format(
                        "### Curated Hot Memory (MEMORY.md) [%d/%d chars (%d%%), %d entries]\n",
                        budget.usedChars(),
                        budget.maxChars(),
                        budget.percentUsed(),
                        budget.entryCount()));
        if (entries.isEmpty()) {
            sb.append("(empty)");
        } else {
            for (String entry : entries) {
                sb.append("- ").append(entry).append("\n");
            }
        }
        return sb.toString().stripTrailing();
    }

    private static String formatProjectNotesList(
            MemoryService memoryService, String agentId, String projectId) {
        List<SqliteMemoryRepository.MemoryNoteRecord> records =
                memoryService.listActiveNoteRecords(agentId, MemoryScope.PROJECT, projectId);
        StringBuilder sb = new StringBuilder();
        sb.append(
                String.format(
                        "### Warm Project Notes [%d/%d notes]\n",
                        records.size(), MemoryService.MAX_ACTIVE_NOTES_PER_SCOPE));
        if (records.isEmpty()) {
            sb.append("(empty)");
        } else {
            for (SqliteMemoryRepository.MemoryNoteRecord rec : records) {
                sb.append(
                        String.format(
                                "- `%s` (%d chars, %d hits)\n",
                                rec.key(),
                                rec.content() != null ? rec.content().length() : 0,
                                rec.accessCount()));
            }
        }
        return sb.toString().stripTrailing();
    }

    private static String formatUserPreferencesList(
            DialecticUserModelingService dialectic, String agentId) {
        DialecticUserModelingService.PeerSnapshot snapshot = dialectic.getSnapshot(agentId);
        List<DialecticUserModelingService.DialecticClaim> claims =
                dialectic.listClaims(
                        agentId, DialecticUserModelingService.MAX_ACTIVE_CLAIMS_PER_AGENT);
        StringBuilder sb = new StringBuilder();
        sb.append(
                String.format(
                        "### Layer 3 User Model [USER.md Budget: %d/%d chars, %d active claims]\n",
                        snapshot.userPeerMarkdown().length(),
                        DialecticUserModelingService.USER_PEER_CHAR_BUDGET,
                        claims.size()));
        if (!snapshot.userPeerMarkdown().isBlank()) {
            sb.append(snapshot.userPeerMarkdown()).append("\n");
        }
        for (DialecticUserModelingService.DialecticClaim c : claims) {
            sb.append(
                    String.format(
                            "- [%s/%s | key=%s | conf=%.2f] %s\n",
                            c.peerType(),
                            c.dimension(),
                            c.contextCondition(),
                            c.confidence(),
                            c.thesisStatement()));
        }
        return sb.toString().stripTrailing();
    }
}
