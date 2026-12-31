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

import ai.emailclaw.emailclaw.storage.AppContext;
import ai.emailclaw.emailclaw.storage.WorkspacePaths;
import ai.emailclaw.emailclaw.storage.sqlite.CjkFtsTokenizer;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.model.Model;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import tools.jackson.databind.ObjectMapper;

/**
 * Hard-budgeted store for Hermes Layer 2 Hot Persistent Memory ({@code MEMORY.md}).
 *
 * <p>Unlike unbounded append-only memory files, {@code CuratedMemoryStore} enforces a strict
 * character budget (default {@value #DEFAULT_MEMORY_CHAR_BUDGET} characters) so the agent is forced
 * to curate, merge, replace, and evict obsolete facts rather than letting context bloat. Also
 * provides session-level frozen snapshot caching to preserve LLM Prompt Cache prefixes within a
 * conversation.
 */
public class CuratedMemoryStore {

    private static final Logger LOGGER = Logger.getLogger(CuratedMemoryStore.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Default hard character budget for the rendered curated {@code MEMORY.md} bullet list. */
    public static final int DEFAULT_MEMORY_CHAR_BUDGET = 2500;

    private static final int NEAR_CAPACITY_PERCENT = 80;
    private static final int MAX_FROZEN_SESSIONS = 256;
    private static final String HEADER = "# MEMORY";
    private static final String DEFAULT_BOILERPLATE = "Long-term memory notes.";

    /**
     * Immutable snapshot of curated memory quota utilization.
     *
     * @param usedChars rendered character length currently in {@code MEMORY.md}
     * @param maxChars configured hard character ceiling
     * @param entryCount number of bullet facts
     * @param percentUsed percentage of hard character budget consumed
     * @param nearCapacity {@code true} when utilization reaches or exceeds {@value
     *     #NEAR_CAPACITY_PERCENT}%
     */
    public record MemoryBudgetStatus(
            int usedChars, int maxChars, int entryCount, int percentUsed, boolean nearCapacity) {}

    /**
     * Immutable result of a curated memory mutation ({@code add}, {@code replace}, {@code remove},
     * or {@code compact}).
     *
     * @param success whether the mutation succeeded
     * @param message descriptive outcome with budget telemetry
     * @param budget post-mutation budget snapshot
     */
    public record MutationResult(boolean success, String message, MemoryBudgetStatus budget) {}

    /**
     * Immutable session-level frozen snapshot combining curated hot memory and dialectic peer
     * models so repeated reasoning turns within the same session hit the LLM Prompt Cache cleanly.
     *
     * @param curatedMemoryMarkdown rendered curated bullets from {@code MEMORY.md}
     * @param curatedBudget budget status of {@code MEMORY.md}
     * @param userPeerMarkdown bounded User Peer snapshot from {@code DialecticUserModelingService}
     * @param agentPeerMarkdown bounded Agent Peer collaboration contract
     * @param userModelVersion monotonically increasing snapshot version
     * @param userModelMaxChars hard character ceiling for {@code USER.md}
     * @param agentContractMaxChars hard character ceiling for {@code PROFILE.md}
     */
    public record FrozenMemorySnapshot(
            String curatedMemoryMarkdown,
            MemoryBudgetStatus curatedBudget,
            String userPeerMarkdown,
            String agentPeerMarkdown,
            int userModelVersion,
            int userModelMaxChars,
            int agentContractMaxChars) {}

    private record EntryLookupResult(int index, String errorMessage) {}

    private final AppContext appContext;
    private final int memoryCharBudget;
    private final MemoryChangeProposalQueue proposalQueue;
    private final ConcurrentHashMap<String, Object> agentLocks = new ConcurrentHashMap<>();
    private final Map<String, FrozenMemorySnapshot> frozenSessionSnapshots =
            Collections.synchronizedMap(
                    new LinkedHashMap<>(64, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(
                                Map.Entry<String, FrozenMemorySnapshot> eldest) {
                            return size() > MAX_FROZEN_SESSIONS;
                        }
                    });

    /**
     * Constructs a {@code CuratedMemoryStore} using the default {@value
     * #DEFAULT_MEMORY_CHAR_BUDGET}-character hard ceiling.
     *
     * @param appContext application persistence context
     */
    public CuratedMemoryStore(AppContext appContext) {
        this(appContext, DEFAULT_MEMORY_CHAR_BUDGET, null);
    }

    /**
     * Constructs a {@code CuratedMemoryStore} with the default ceiling and an optional proposal
     * review queue via Pure DI.
     */
    public CuratedMemoryStore(AppContext appContext, MemoryChangeProposalQueue proposalQueue) {
        this(appContext, DEFAULT_MEMORY_CHAR_BUDGET, proposalQueue);
    }

    /**
     * Constructs a {@code CuratedMemoryStore} with a custom character ceiling via Pure DI.
     *
     * @param appContext application persistence context
     * @param memoryCharBudget hard character budget (clamped to minimum 200 chars)
     */
    public CuratedMemoryStore(AppContext appContext, int memoryCharBudget) {
        this(appContext, memoryCharBudget, null);
    }

    /**
     * Constructs a {@code CuratedMemoryStore} with a custom character ceiling and optional review
     * queue via Pure DI.
     *
     * @param appContext application persistence context
     * @param memoryCharBudget hard character budget (clamped to minimum 200 chars)
     * @param proposalQueue optional staging queue for human review before committing mutations
     */
    public CuratedMemoryStore(
            AppContext appContext, int memoryCharBudget, MemoryChangeProposalQueue proposalQueue) {
        this.appContext = Objects.requireNonNull(appContext, "appContext must not be null");
        this.memoryCharBudget = Math.max(200, memoryCharBudget);
        this.proposalQueue = proposalQueue;
        LOGGER.log(
                Level.INFO,
                "CuratedMemoryStore initialized with hard budget={0} chars",
                this.memoryCharBudget);
    }

    /**
     * Returns the configured hard character ceiling for {@code MEMORY.md}.
     *
     * @return hard character ceiling
     */
    public int getMemoryCharBudget() {
        return memoryCharBudget;
    }

    /**
     * Resolves the canonical workspace {@code MEMORY.md} path for an agent.
     *
     * @param agentId agent identifier
     * @return absolute normalized {@code MEMORY.md} path
     */
    public Path memoryFilePath(String agentId) {
        return appContext
                .workspaceFor(agentId)
                .toAbsolutePath()
                .normalize()
                .resolve(WorkspacePaths.MEMORY_MD);
    }

    /**
     * Reads and parses all curated bullet entries from the agent's {@code MEMORY.md}.
     *
     * @param agentId agent identifier
     * @return ordered list of curated fact strings (without leading {@code "- "})
     */
    public List<String> listEntries(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return List.of();
        }
        synchronized (lockFor(agentId)) {
            return readEntriesUnsafe(agentId);
        }
    }

    /**
     * Returns the rendered Markdown bullet list for {@code MEMORY.md} (empty string if no curated
     * facts exist yet).
     *
     * @param agentId agent identifier
     * @return rendered curated bullets
     */
    public String readCuratedMarkdown(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return "";
        }
        synchronized (lockFor(agentId)) {
            return renderEntries(readEntriesUnsafe(agentId));
        }
    }

    /**
     * Computes current character budget utilization for an agent's curated {@code MEMORY.md}.
     *
     * @param agentId agent identifier
     * @return {@link MemoryBudgetStatus}
     */
    public MemoryBudgetStatus getBudgetStatus(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return new MemoryBudgetStatus(0, memoryCharBudget, 0, 0, false);
        }
        synchronized (lockFor(agentId)) {
            List<String> entries = readEntriesUnsafe(agentId);
            return computeBudgetStatus(entries);
        }
    }

    /**
     * Adds a concise fact to {@code MEMORY.md}, rejecting additions that would exceed the hard
     * character budget and skipping case-insensitive duplicates.
     *
     * @param agentId agent identifier
     * @param fact concise fact statement
     * @return {@link MutationResult}
     */
    public MutationResult addEntry(String agentId, String fact) {
        if (agentId == null || agentId.isBlank()) {
            return new MutationResult(
                    false,
                    "Error: agentId is required.",
                    new MemoryBudgetStatus(0, memoryCharBudget, 0, 0, false));
        }
        String normalized = normalizeEntry(fact);
        synchronized (lockFor(agentId)) {
            List<String> entries = readEntriesUnsafe(agentId);
            MemoryBudgetStatus currentStatus = computeBudgetStatus(entries);
            if (normalized.isEmpty()) {
                return new MutationResult(
                        false, "Error: fact content must not be empty.", currentStatus);
            }
            for (String existing : entries) {
                if (existing.equalsIgnoreCase(normalized)) {
                    return new MutationResult(
                            true,
                            "Entry already exists in MEMORY.md (skipped duplicate)."
                                    + formatBudgetSuffix(currentStatus),
                            currentStatus);
                }
            }
            List<String> candidate = new ArrayList<>(entries);
            candidate.add(normalized);
            int projectedChars = renderEntries(candidate).length();
            if (projectedChars > memoryCharBudget) {
                return new MutationResult(
                        false,
                        "REJECTED: Curated MEMORY.md hard character budget exceeded ("
                                + projectedChars
                                + "/"
                                + memoryCharBudget
                                + " chars). Remove or replace outdated facts first using"
                                + " action='remove' or action='replace' before adding new facts.",
                        currentStatus);
            }
            String beforeMd = renderEntries(entries);
            String afterMd = renderEntries(candidate);
            if (shouldStageReview(agentId) && !beforeMd.equals(afterMd)) {
                MemoryChangeProposal proposal =
                        proposalQueue.stageProposal(
                                agentId,
                                "",
                                "",
                                MemoryChangeTier.CURATED_MEMORY,
                                MemoryChangeSource.AGENT_TOOL,
                                MemoryChangeAction.ADD,
                                WorkspacePaths.MEMORY_MD,
                                "Add fact to MEMORY.md: " + truncateSummary(normalized),
                                "Agent proposed adding a durable fact to hot curated memory.",
                                beforeMd,
                                afterMd,
                                toJsonPayload(Map.of("op", "ADD", "fact", normalized)));
                return new MutationResult(
                        true,
                        "Queued MEMORY.md change for user review (proposalId="
                                + proposal.shortId()
                                + "): added fact pending approval."
                                + formatBudgetSuffix(currentStatus),
                        currentStatus);
            }
            writeEntriesAtomic(agentId, candidate);
            MemoryBudgetStatus after = computeBudgetStatus(candidate);
            LOGGER.log(
                    Level.INFO,
                    "Curated MEMORY.md added entry for agent={0}: {1}/{2} chars ({3} entries)",
                    new Object[] {
                        agentId, after.usedChars(), after.maxChars(), after.entryCount()
                    });
            return new MutationResult(
                    true, "Added entry to MEMORY.md." + formatBudgetSuffix(after), after);
        }
    }

    /** Commits an {@code addEntry} mutation directly without re-entering review staging. */
    MutationResult addEntryDirect(String agentId, String fact) {
        if (agentId == null || agentId.isBlank()) {
            return new MutationResult(
                    false,
                    "Error: agentId is required.",
                    new MemoryBudgetStatus(0, memoryCharBudget, 0, 0, false));
        }
        String normalized = normalizeEntry(fact);
        synchronized (lockFor(agentId)) {
            List<String> entries = readEntriesUnsafe(agentId);
            MemoryBudgetStatus currentStatus = computeBudgetStatus(entries);
            if (normalized.isEmpty()) {
                return new MutationResult(
                        false, "Error: fact content must not be empty.", currentStatus);
            }
            for (String existing : entries) {
                if (existing.equalsIgnoreCase(normalized)) {
                    return new MutationResult(
                            true,
                            "Entry already exists in MEMORY.md (skipped duplicate)."
                                    + formatBudgetSuffix(currentStatus),
                            currentStatus);
                }
            }
            List<String> candidate = new ArrayList<>(entries);
            candidate.add(normalized);
            int projectedChars = renderEntries(candidate).length();
            if (projectedChars > memoryCharBudget) {
                return new MutationResult(
                        false,
                        "REJECTED: Curated MEMORY.md hard character budget exceeded ("
                                + projectedChars
                                + "/"
                                + memoryCharBudget
                                + " chars). Remove or replace outdated facts first.",
                        currentStatus);
            }
            writeEntriesAtomic(agentId, candidate);
            MemoryBudgetStatus after = computeBudgetStatus(candidate);
            return new MutationResult(
                    true, "Added entry to MEMORY.md." + formatBudgetSuffix(after), after);
        }
    }

    /**
     * Replaces an existing entry uniquely matching {@code oldText} with {@code newText} under the
     * hard character budget.
     *
     * @param agentId agent identifier
     * @param oldText unique substring identifying the target entry
     * @param newText replacement fact statement
     * @return {@link MutationResult}
     */
    public MutationResult replaceEntry(String agentId, String oldText, String newText) {
        if (agentId == null || agentId.isBlank()) {
            return new MutationResult(
                    false,
                    "Error: agentId is required.",
                    new MemoryBudgetStatus(0, memoryCharBudget, 0, 0, false));
        }
        String normalizedNew = normalizeEntry(newText);
        synchronized (lockFor(agentId)) {
            List<String> entries = readEntriesUnsafe(agentId);
            MemoryBudgetStatus currentStatus = computeBudgetStatus(entries);
            if (oldText == null || oldText.isBlank() || normalizedNew.isEmpty()) {
                return new MutationResult(
                        false,
                        "Error: oldText and new content are required for replace.",
                        currentStatus);
            }
            EntryLookupResult lookup =
                    resolveUniqueEntryIndex(entries, oldText.trim(), currentStatus);
            if (lookup.index() < 0) {
                return new MutationResult(false, lookup.errorMessage(), currentStatus);
            }
            List<String> candidate = new ArrayList<>(entries);
            candidate.set(lookup.index(), normalizedNew);
            int projectedChars = renderEntries(candidate).length();
            if (projectedChars > memoryCharBudget) {
                return new MutationResult(
                        false,
                        "REJECTED: Replaced entry exceeds curated MEMORY.md hard character budget ("
                                + projectedChars
                                + "/"
                                + memoryCharBudget
                                + " chars). Shorten the replacement text or remove other entries.",
                        currentStatus);
            }
            String beforeMd = renderEntries(entries);
            String afterMd = renderEntries(candidate);
            if (shouldStageReview(agentId) && !beforeMd.equals(afterMd)) {
                MemoryChangeProposal proposal =
                        proposalQueue.stageProposal(
                                agentId,
                                "",
                                "",
                                MemoryChangeTier.CURATED_MEMORY,
                                MemoryChangeSource.AGENT_TOOL,
                                MemoryChangeAction.REPLACE,
                                WorkspacePaths.MEMORY_MD,
                                "Replace fact in MEMORY.md: " + truncateSummary(normalizedNew),
                                "Agent proposed updating an existing curated memory entry.",
                                beforeMd,
                                afterMd,
                                toJsonPayload(
                                        Map.of(
                                                "op",
                                                "REPLACE",
                                                "oldText",
                                                oldText.trim(),
                                                "newText",
                                                normalizedNew)));
                return new MutationResult(
                        true,
                        "Queued MEMORY.md change for user review (proposalId="
                                + proposal.shortId()
                                + "): replaced entry pending approval."
                                + formatBudgetSuffix(currentStatus),
                        currentStatus);
            }
            writeEntriesAtomic(agentId, candidate);
            MemoryBudgetStatus after = computeBudgetStatus(candidate);
            LOGGER.log(
                    Level.INFO,
                    "Curated MEMORY.md replaced entry for agent={0}: {1}/{2} chars",
                    new Object[] {agentId, after.usedChars(), after.maxChars()});
            return new MutationResult(
                    true, "Replaced entry in MEMORY.md." + formatBudgetSuffix(after), after);
        }
    }

    /** Commits a {@code replaceEntry} mutation directly without re-entering review staging. */
    MutationResult replaceEntryDirect(String agentId, String oldText, String newText) {
        if (agentId == null || agentId.isBlank()) {
            return new MutationResult(
                    false,
                    "Error: agentId is required.",
                    new MemoryBudgetStatus(0, memoryCharBudget, 0, 0, false));
        }
        String normalizedNew = normalizeEntry(newText);
        synchronized (lockFor(agentId)) {
            List<String> entries = readEntriesUnsafe(agentId);
            MemoryBudgetStatus currentStatus = computeBudgetStatus(entries);
            if (oldText == null || oldText.isBlank() || normalizedNew.isEmpty()) {
                return new MutationResult(
                        false,
                        "Error: oldText and new content are required for replace.",
                        currentStatus);
            }
            EntryLookupResult lookup =
                    resolveUniqueEntryIndex(entries, oldText.trim(), currentStatus);
            if (lookup.index() < 0) {
                return new MutationResult(false, lookup.errorMessage(), currentStatus);
            }
            List<String> candidate = new ArrayList<>(entries);
            candidate.set(lookup.index(), normalizedNew);
            int projectedChars = renderEntries(candidate).length();
            if (projectedChars > memoryCharBudget) {
                return new MutationResult(
                        false,
                        "REJECTED: Replaced entry exceeds curated MEMORY.md hard character budget ("
                                + projectedChars
                                + "/"
                                + memoryCharBudget
                                + " chars).",
                        currentStatus);
            }
            writeEntriesAtomic(agentId, candidate);
            MemoryBudgetStatus after = computeBudgetStatus(candidate);
            return new MutationResult(
                    true, "Replaced entry in MEMORY.md." + formatBudgetSuffix(after), after);
        }
    }

    /**
     * Removes an existing entry uniquely matching {@code oldText} from {@code MEMORY.md}.
     *
     * @param agentId agent identifier
     * @param oldText unique substring identifying the entry to remove
     * @return {@link MutationResult}
     */
    public MutationResult removeEntry(String agentId, String oldText) {
        if (agentId == null || agentId.isBlank()) {
            return new MutationResult(
                    false,
                    "Error: agentId is required.",
                    new MemoryBudgetStatus(0, memoryCharBudget, 0, 0, false));
        }
        synchronized (lockFor(agentId)) {
            List<String> entries = readEntriesUnsafe(agentId);
            MemoryBudgetStatus currentStatus = computeBudgetStatus(entries);
            if (oldText == null || oldText.isBlank()) {
                return new MutationResult(
                        false, "Error: oldText is required for remove.", currentStatus);
            }
            EntryLookupResult lookup =
                    resolveUniqueEntryIndex(entries, oldText.trim(), currentStatus);
            if (lookup.index() < 0) {
                return new MutationResult(false, lookup.errorMessage(), currentStatus);
            }
            List<String> candidate = new ArrayList<>(entries);
            String removed = candidate.remove(lookup.index());
            String beforeMd = renderEntries(entries);
            String afterMd = renderEntries(candidate);
            if (shouldStageReview(agentId) && !beforeMd.equals(afterMd)) {
                MemoryChangeProposal proposal =
                        proposalQueue.stageProposal(
                                agentId,
                                "",
                                "",
                                MemoryChangeTier.CURATED_MEMORY,
                                MemoryChangeSource.AGENT_TOOL,
                                MemoryChangeAction.REMOVE,
                                WorkspacePaths.MEMORY_MD,
                                "Remove fact from MEMORY.md: " + truncateSummary(removed),
                                "Agent proposed removing an outdated curated memory entry.",
                                beforeMd,
                                afterMd,
                                toJsonPayload(Map.of("op", "REMOVE", "oldText", removed)));
                return new MutationResult(
                        true,
                        "Queued MEMORY.md change for user review (proposalId="
                                + proposal.shortId()
                                + "): removed entry pending approval."
                                + formatBudgetSuffix(currentStatus),
                        currentStatus);
            }
            writeEntriesAtomic(agentId, candidate);
            MemoryBudgetStatus after = computeBudgetStatus(candidate);
            LOGGER.log(
                    Level.INFO,
                    "Curated MEMORY.md removed entry for agent={0} (removed={1}): {2}/{3} chars",
                    new Object[] {
                        agentId,
                        removed.length() > 40 ? removed.substring(0, 40) + "..." : removed,
                        after.usedChars(),
                        after.maxChars()
                    });
            return new MutationResult(
                    true, "Removed entry from MEMORY.md." + formatBudgetSuffix(after), after);
        }
    }

    /** Commits a {@code removeEntry} mutation directly without re-entering review staging. */
    MutationResult removeEntryDirect(String agentId, String oldText) {
        if (agentId == null || agentId.isBlank()) {
            return new MutationResult(
                    false,
                    "Error: agentId is required.",
                    new MemoryBudgetStatus(0, memoryCharBudget, 0, 0, false));
        }
        synchronized (lockFor(agentId)) {
            List<String> entries = readEntriesUnsafe(agentId);
            MemoryBudgetStatus currentStatus = computeBudgetStatus(entries);
            if (oldText == null || oldText.isBlank()) {
                return new MutationResult(
                        false, "Error: oldText is required for remove.", currentStatus);
            }
            EntryLookupResult lookup =
                    resolveUniqueEntryIndex(entries, oldText.trim(), currentStatus);
            if (lookup.index() < 0) {
                return new MutationResult(false, lookup.errorMessage(), currentStatus);
            }
            List<String> candidate = new ArrayList<>(entries);
            candidate.remove(lookup.index());
            writeEntriesAtomic(agentId, candidate);
            MemoryBudgetStatus after = computeBudgetStatus(candidate);
            return new MutationResult(
                    true, "Removed entry from MEMORY.md." + formatBudgetSuffix(after), after);
        }
    }

    /**
     * Searches curated {@code MEMORY.md} entries using CJK-aware tokenization and substring
     * matching.
     *
     * @param agentId agent identifier
     * @param query search keywords
     * @return matching curated bullet strings ranked by token hit count
     */
    public List<String> searchEntries(String agentId, String query) {
        if (agentId == null || agentId.isBlank() || query == null || query.isBlank()) {
            return List.of();
        }
        List<String> entries = listEntries(agentId);
        if (entries.isEmpty()) {
            return List.of();
        }
        String normalizedQuery = query.trim().toLowerCase(Locale.ROOT);
        String tokenizedQuery = CjkFtsTokenizer.tokenizeForIndex(normalizedQuery);
        Set<String> queryTokens = new LinkedHashSet<>();
        for (String tok : tokenizedQuery.split("\\s+")) {
            if (!tok.isBlank()) {
                queryTokens.add(tok);
            }
        }
        List<Map.Entry<String, Integer>> scored = new ArrayList<>();
        for (String entry : entries) {
            int score = 0;
            if (entry.toLowerCase(Locale.ROOT).contains(normalizedQuery)) {
                score += 100;
            }
            if (!queryTokens.isEmpty()) {
                String entryTokensStr =
                        " "
                                + CjkFtsTokenizer.tokenizeForIndex(entry.toLowerCase(Locale.ROOT))
                                + " ";
                for (String qt : queryTokens) {
                    if (entryTokensStr.contains(" " + qt + " ")) {
                        score += qt.length() >= 2 ? 10 : 1;
                    }
                }
            }
            if (score > 0) {
                scored.add(Map.entry(entry, score));
            }
        }
        return scored.stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder()))
                .map(Map.Entry::getKey)
                .toList();
    }

    /**
     * Merges a post-compaction conversation summary into {@code MEMORY.md} while deduplicating
     * facts, dropping superseded items, and strictly enforcing {@link #memoryCharBudget}. Uses the
     * optional LLM when provided, falling back deterministically if offline or on error.
     *
     * @param agentId agent identifier
     * @param summary compaction summary or daily flush digest to merge
     * @param optionalModel optional LLM model for semantic consolidation
     * @return {@link MutationResult}
     */
    public MutationResult mergeCompactionSummary(
            String agentId, String summary, Model optionalModel) {
        return mergeCompactionSummary(
                agentId, summary, optionalModel, MemoryChangeSource.COMPACTION_SYNC);
    }

    /**
     * Merges a compaction summary or performs in-place compaction with an explicit proposal source
     * tag so the review dialog clearly attributes background consolidations.
     */
    public MutationResult mergeCompactionSummary(
            String agentId, String summary, Model optionalModel, MemoryChangeSource source) {
        if (agentId == null || agentId.isBlank()) {
            return new MutationResult(
                    false,
                    "Error: agentId is required.",
                    new MemoryBudgetStatus(0, memoryCharBudget, 0, 0, false));
        }
        List<String> existingSnapshot;
        synchronized (lockFor(agentId)) {
            existingSnapshot = readEntriesUnsafe(agentId);
        }

        List<String> llmMerged = null;
        if (optionalModel != null
                && ((summary != null && !summary.isBlank()) || !existingSnapshot.isEmpty())) {
            llmMerged = tryLlmConsolidate(existingSnapshot, summary, optionalModel);
        }

        synchronized (lockFor(agentId)) {
            List<String> latest = readEntriesUnsafe(agentId);
            List<String> resultEntries;
            if (llmMerged != null && !llmMerged.isEmpty()) {
                resultEntries = new ArrayList<>(llmMerged);
                // Preserve any entries written concurrently during the LLM call if they still fit
                for (String item : latest) {
                    if (existingSnapshot.stream().noneMatch(e -> e.equalsIgnoreCase(item))) {
                        addUniqueIgnoreCase(resultEntries, item);
                    }
                }
            } else {
                resultEntries = deterministicMerge(latest, summary);
            }
            enforceHardBudgetOnEntries(resultEntries);
            String beforeMd = renderEntries(latest);
            String afterMd = renderEntries(resultEntries);
            MemoryBudgetStatus currentStatus = computeBudgetStatus(latest);
            MemoryChangeSource effectiveSource =
                    source != null ? source : MemoryChangeSource.COMPACTION_SYNC;
            if (shouldStageReview(agentId) && !beforeMd.equals(afterMd)) {
                String label =
                        effectiveSource == MemoryChangeSource.MEMORY_CURATOR
                                ? "Compact curated MEMORY.md"
                                : "Merge compaction digest into MEMORY.md";
                MemoryChangeProposal proposal =
                        proposalQueue.stageProposal(
                                agentId,
                                "",
                                "",
                                MemoryChangeTier.CURATED_MEMORY,
                                effectiveSource,
                                MemoryChangeAction.COMPACT,
                                WorkspacePaths.MEMORY_MD,
                                label,
                                "Background consolidation merged or compacted curated entries"
                                        + " within the "
                                        + memoryCharBudget
                                        + "-char ceiling.",
                                beforeMd,
                                afterMd,
                                toJsonPayload(Map.of("op", "COMPACT")));
                return new MutationResult(
                        true,
                        "Queued MEMORY.md compaction for user review (proposalId="
                                + proposal.shortId()
                                + ")."
                                + formatBudgetSuffix(currentStatus),
                        currentStatus);
            }
            writeEntriesAtomic(agentId, resultEntries);
            MemoryBudgetStatus after = computeBudgetStatus(resultEntries);
            LOGGER.log(
                    Level.INFO,
                    "Merged and compacted MEMORY.md for agent={0}: {1}/{2} chars ({3} entries)",
                    new Object[] {
                        agentId, after.usedChars(), after.maxChars(), after.entryCount()
                    });
            return new MutationResult(
                    true, "Compacted MEMORY.md." + formatBudgetSuffix(after), after);
        }
    }

    /**
     * Re-compacts {@code MEMORY.md} in-place without adding new content so oversized or nearly full
     * memory snapshots stay well inside {@link #memoryCharBudget}.
     *
     * @param agentId agent identifier
     * @param optionalModel optional LLM model for semantic compaction
     * @return {@link MutationResult}
     */
    public MutationResult compactCuratedMemory(String agentId, Model optionalModel) {
        return compactCuratedMemory(agentId, optionalModel, MemoryChangeSource.MEMORY_CURATOR);
    }

    /** Re-compacts {@code MEMORY.md} in-place attributing the proposal to {@code source}. */
    public MutationResult compactCuratedMemory(
            String agentId, Model optionalModel, MemoryChangeSource source) {
        return mergeCompactionSummary(agentId, "", optionalModel, source);
    }

    /**
     * Applies user-edited curated Markdown directly after validating the hard character budget.
     */
    MutationResult applyApprovedMarkdown(String agentId, String markdown) {
        if (agentId == null || agentId.isBlank()) {
            return new MutationResult(
                    false,
                    "Error: agentId is required.",
                    new MemoryBudgetStatus(0, memoryCharBudget, 0, 0, false));
        }
        synchronized (lockFor(agentId)) {
            List<String> current = readEntriesUnsafe(agentId);
            MemoryBudgetStatus currentStatus = computeBudgetStatus(current);
            List<String> parsed = parseEntriesFromMarkdown(markdown);
            int projectedChars = renderEntries(parsed).length();
            if (projectedChars > memoryCharBudget) {
                return new MutationResult(
                        false,
                        "REJECTED: Edited MEMORY.md exceeds hard character budget ("
                                + projectedChars
                                + "/"
                                + memoryCharBudget
                                + " chars).",
                        currentStatus);
            }
            writeEntriesAtomic(agentId, parsed);
            MemoryBudgetStatus after = computeBudgetStatus(parsed);
            return new MutationResult(
                    true, "Applied approved MEMORY.md changes." + formatBudgetSuffix(after), after);
        }
    }

    /**
     * Applies an unedited compaction proposal while preserving any live entries added concurrently
     * since {@code beforeMarkdown} was captured.
     */
    MutationResult applyApprovedCompaction(
            String agentId, String beforeMarkdown, String proposedMarkdown) {
        synchronized (lockFor(agentId)) {
            List<String> beforeEntries = parseEntriesFromMarkdown(beforeMarkdown);
            List<String> latestEntries = readEntriesUnsafe(agentId);
            List<String> proposedEntries =
                    new ArrayList<>(parseEntriesFromMarkdown(proposedMarkdown));
            for (String item : latestEntries) {
                if (beforeEntries.stream().noneMatch(b -> b.equalsIgnoreCase(item))) {
                    addUniqueIgnoreCase(proposedEntries, item);
                }
            }
            enforceHardBudgetOnEntries(proposedEntries);
            writeEntriesAtomic(agentId, proposedEntries);
            MemoryBudgetStatus after = computeBudgetStatus(proposedEntries);
            return new MutationResult(
                    true, "Applied compacted MEMORY.md." + formatBudgetSuffix(after), after);
        }
    }

    /**
     * Returns a session-level frozen snapshot of Layer 2 Curated Memory ({@code MEMORY.md}) and
     * Layer 3 Dialectic User Model ({@code USER.md} / {@code PROFILE.md}). Calling this repeatedly
     * with the same non-default {@code sessionId} returns the identical frozen prefix to maximize
     * LLM Prompt Cache hits.
     *
     * @param sessionId active session identifier
     * @param agentId agent identifier
     * @param dialecticService optional dialectic user modeling service
     * @return session-frozen {@link FrozenMemorySnapshot}
     */
    public FrozenMemorySnapshot getOrFreezeSessionSnapshot(
            String sessionId, String agentId, DialecticUserModelingService dialecticService) {
        boolean cacheable =
                sessionId != null && !sessionId.isBlank() && !"default".equals(sessionId);
        String cacheKey = cacheable ? sessionId + "|" + agentId : null;
        if (cacheKey != null) {
            FrozenMemorySnapshot cached = frozenSessionSnapshots.get(cacheKey);
            if (cached != null) {
                LOGGER.log(
                        Level.FINE,
                        "Reusing frozen memory snapshot for prompt cache stability: session={0},"
                                + " agent={1}",
                        new Object[] {sessionId, agentId});
                return cached;
            }
        }

        MemoryBudgetStatus budget = getBudgetStatus(agentId);
        String curatedMd =
                DialecticUserModelingService.enforceMarkdownBudget(
                        readCuratedMarkdown(agentId), memoryCharBudget);
        String userMd = "";
        String agentMd = "";
        int version = 0;
        if (dialecticService != null) {
            DialecticUserModelingService.PeerSnapshot peer = dialecticService.getSnapshot(agentId);
            userMd =
                    DialecticUserModelingService.enforceMarkdownBudget(
                            peer.userPeerMarkdown(),
                            DialecticUserModelingService.USER_PEER_CHAR_BUDGET);
            agentMd =
                    DialecticUserModelingService.enforceMarkdownBudget(
                            peer.agentPeerMarkdown(),
                            DialecticUserModelingService.AGENT_PEER_CHAR_BUDGET);
            version = peer.version();
        }
        FrozenMemorySnapshot snapshot =
                new FrozenMemorySnapshot(
                        curatedMd,
                        budget,
                        userMd,
                        agentMd,
                        version,
                        DialecticUserModelingService.USER_PEER_CHAR_BUDGET,
                        DialecticUserModelingService.AGENT_PEER_CHAR_BUDGET);
        if (cacheKey != null) {
            frozenSessionSnapshots.putIfAbsent(cacheKey, snapshot);
            FrozenMemorySnapshot winner = frozenSessionSnapshots.get(cacheKey);
            if (winner != null) {
                snapshot = winner;
            }
        }
        LOGGER.log(
                Level.FINE,
                "Captured frozen memory snapshot: session={0}, agent={1}, curatedChars={2},"
                        + " userChars={3}",
                new Object[] {sessionId, agentId, curatedMd.length(), userMd.length()});
        return snapshot;
    }

    /**
     * Evicts any cached frozen snapshot for {@code (sessionId, agentId)}.
     *
     * @param sessionId session identifier
     * @param agentId agent identifier
     */
    public void invalidateSessionSnapshot(String sessionId, String agentId) {
        if (sessionId != null && agentId != null) {
            frozenSessionSnapshots.remove(sessionId + "|" + agentId);
        }
    }

    /**
     * Evicts all cached frozen session snapshots belonging to {@code agentId} so approved memory
     * changes take effect immediately on the next reasoning turn.
     */
    public void invalidateAgentSnapshots(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return;
        }
        String suffix = "|" + agentId;
        synchronized (frozenSessionSnapshots) {
            frozenSessionSnapshots.keySet().removeIf(key -> key.endsWith(suffix));
        }
    }

    private boolean shouldStageReview(String agentId) {
        return proposalQueue != null && proposalQueue.shouldRequireReview(agentId);
    }

    private static String truncateSummary(String text) {
        if (text == null) {
            return "";
        }
        String clean = text.strip();
        return clean.length() <= 60 ? clean : clean.substring(0, 57) + "...";
    }

    private static String toJsonPayload(Map<String, Object> payload) {
        try {
            return MAPPER.writeValueAsString(payload);
        } catch (Exception e) {
            return "{}";
        }
    }

    private Object lockFor(String agentId) {
        return agentLocks.computeIfAbsent(agentId, k -> new Object());
    }

    private List<String> readEntriesUnsafe(String agentId) {
        Path file = memoryFilePath(agentId);
        if (!Files.isRegularFile(file)) {
            return new ArrayList<>();
        }
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            return parseEntriesFromMarkdown(raw);
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Failed to read MEMORY.md for agent=" + agentId, e);
            return new ArrayList<>();
        }
    }

    private void writeEntriesAtomic(String agentId, List<String> entries) {
        Path file = memoryFilePath(agentId);
        Path tmp = null;
        try {
            Files.createDirectories(file.getParent());
            String body =
                    entries.isEmpty()
                            ? HEADER + "\n\n" + DEFAULT_BOILERPLATE + "\n"
                            : HEADER + "\n\n" + renderEntries(entries) + "\n";
            tmp = Files.createTempFile(file.getParent(), ".MEMORY-", ".tmp");
            Files.writeString(tmp, body, StandardCharsets.UTF_8);
            try {
                Files.move(
                        tmp,
                        file,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Failed to write MEMORY.md for agent=" + agentId, e);
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // Best-effort cleanup of temp file
                }
            }
        }
    }

    private static List<String> parseEntriesFromMarkdown(String raw) {
        List<String> entries = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return entries;
        }
        for (String line : raw.split("\\R")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty()
                    || trimmed.startsWith("#")
                    || DEFAULT_BOILERPLATE.equalsIgnoreCase(trimmed)
                    || "None".equalsIgnoreCase(trimmed)) {
                continue;
            }
            String normalized = normalizeEntry(trimmed);
            if (!normalized.isEmpty()) {
                addUniqueIgnoreCase(entries, normalized);
            }
        }
        return entries;
    }

    private static String normalizeEntry(String raw) {
        if (raw == null) {
            return "";
        }
        String collapsed = raw.replace("\r", " ").replace("\n", " ").strip();
        while (collapsed.startsWith("- ") || collapsed.startsWith("* ")) {
            collapsed = collapsed.substring(2).strip();
        }
        return collapsed;
    }

    private static String renderEntries(List<String> entries) {
        if (entries == null || entries.isEmpty()) {
            return "";
        }
        return entries.stream().map(e -> "- " + e).collect(Collectors.joining("\n"));
    }

    private MemoryBudgetStatus computeBudgetStatus(List<String> entries) {
        int used = renderEntries(entries).length();
        int pct = (int) Math.round(used * 100.0 / memoryCharBudget);
        return new MemoryBudgetStatus(
                used, memoryCharBudget, entries.size(), pct, pct >= NEAR_CAPACITY_PERCENT);
    }

    private static EntryLookupResult resolveUniqueEntryIndex(
            List<String> entries, String needle, MemoryBudgetStatus status) {
        List<Integer> exactMatches = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).contains(needle)) {
                exactMatches.add(i);
            }
        }
        List<Integer> matches = exactMatches;
        if (matches.isEmpty()) {
            String lower = needle.toLowerCase(Locale.ROOT);
            List<Integer> insensitiveMatches = new ArrayList<>();
            for (int i = 0; i < entries.size(); i++) {
                if (entries.get(i).toLowerCase(Locale.ROOT).contains(lower)) {
                    insensitiveMatches.add(i);
                }
            }
            matches = insensitiveMatches;
        }
        if (matches.isEmpty()) {
            return new EntryLookupResult(
                    -1,
                    "No entry matching '"
                            + needle
                            + "' found in MEMORY.md."
                            + formatBudgetSuffix(status));
        }
        if (matches.size() > 1) {
            return new EntryLookupResult(
                    -1,
                    "Ambiguous match: '"
                            + needle
                            + "' matched "
                            + matches.size()
                            + " entries in MEMORY.md. Provide a more specific substring.");
        }
        return new EntryLookupResult(matches.get(0), null);
    }

    private static List<String> deterministicMerge(List<String> existing, String summary) {
        List<String> merged = new ArrayList<>(existing);
        if (summary != null && !summary.isBlank()) {
            for (String line : summary.split("\\R")) {
                String trimmed = line.strip();
                if (trimmed.isEmpty()
                        || trimmed.startsWith("#")
                        || "None".equalsIgnoreCase(trimmed)
                        || DEFAULT_BOILERPLATE.equalsIgnoreCase(trimmed)) {
                    continue;
                }
                String normalized = normalizeEntry(trimmed);
                if (!normalized.isEmpty()) {
                    addUniqueIgnoreCase(merged, normalized);
                }
            }
        }
        return merged;
    }

    private void enforceHardBudgetOnEntries(List<String> entries) {
        while (entries.size() > 1 && renderEntries(entries).length() > memoryCharBudget) {
            // Evict oldest entry at index 0
            entries.remove(0);
        }
        if (entries.size() == 1 && renderEntries(entries).length() > memoryCharBudget) {
            int maxSingleEntryLen = Math.max(10, memoryCharBudget - 5);
            entries.set(0, entries.get(0).substring(0, maxSingleEntryLen) + "...");
        }
    }

    private List<String> tryLlmConsolidate(List<String> existing, String summary, Model model) {
        try {
            String systemPrompt =
                    "You are the Hermes Memory Consolidator. Merge existing MEMORY.md bullet"
                            + " facts and the latest summary into high-density, deduplicated"
                            + " durable facts.\n"
                            + "Rules:\n"
                            + "1. Output ONLY Markdown bullet lines starting with '- '.\n"
                            + "2. Strictly stay under "
                            + memoryCharBudget
                            + " total characters.\n"
                            + "3. Drop outdated or superseded facts and merge overlapping points.\n"
                            + "4. Do NOT include headings, commentary, or temporary session"
                            + " chatter.";
            String userPrompt =
                    "## Current MEMORY.md Bullets\n"
                            + (existing.isEmpty() ? "(empty)" : renderEntries(existing))
                            + "\n\n## New Compaction Summary / Flush Digest\n"
                            + (summary == null || summary.isBlank()
                                    ? "(compact existing only)"
                                    : summary.strip());
            ReActAgent consolidator =
                    ReActAgent.builder()
                            .name("hermes-memory-compactor")
                            .model(model)
                            .maxIters(1)
                            .sysPrompt(systemPrompt)
                            .build();
            Msg response =
                    consolidator
                            .call(Msg.builder().role(MsgRole.USER).textContent(userPrompt).build())
                            .block();
            if (response == null || response.getTextContent() == null) {
                return null;
            }
            List<String> parsed = parseEntriesFromMarkdown(response.getTextContent());
            return parsed.isEmpty() ? null : parsed;
        } catch (Exception e) {
            LOGGER.log(
                    Level.WARNING,
                    "LLM MEMORY.md consolidation failed, falling back to deterministic merge",
                    e);
            return null;
        }
    }

    private static void addUniqueIgnoreCase(List<String> list, String candidate) {
        for (String existing : list) {
            if (existing.equalsIgnoreCase(candidate)) {
                return;
            }
        }
        list.add(candidate);
    }

    private static String formatBudgetSuffix(MemoryBudgetStatus status) {
        String warn =
                status.nearCapacity()
                        ? " WARNING: Curated memory is near capacity — remove or merge outdated"
                                + " facts."
                        : "";
        return String.format(
                " [MEMORY.md Budget: %d/%d chars (%d%%), %d entries].%s",
                status.usedChars(),
                status.maxChars(),
                status.percentUsed(),
                status.entryCount(),
                warn);
    }
}
