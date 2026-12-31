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

import ai.emailclaw.emailclaw.model.ProviderInfo;
import ai.emailclaw.emailclaw.storage.AppContext;
import io.agentscope.core.model.Model;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Memory synchronization and compaction merger bridging Layer 1 (Session Compaction / pre-compact
 * daily flush) into Layer 2 (Warm SQLite FTS5 {@code memory_notes} and Hot curated {@code
 * MEMORY.md}).
 *
 * <p>Replaces unbounded append-only timeline writes with bounded merge-and-compact synthesis inside
 * {@link CuratedMemoryStore}, preventing {@code MEMORY.md} bloat while keeping searchable
 * {@code compaction_latest} project notes indexed in SQLite FTS5.
 */
public class MemoAutoSync implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(MemoAutoSync.class.getName());
    private static final String COMPACTION_NOTE_KEY = "compaction_latest";
    private static final int DAILY_LEDGER_EXCERPT_LIMIT = 2000;

    private final CuratedMemoryStore curatedMemoryStore;
    private final MemoryService memoryService;
    private final AppContext appContext;
    private final ExecutorService executor;
    private final Map<String, String> lastSyncedByScope = new ConcurrentHashMap<>();
    private final Map<String, Long> lastDailyLedgerMtimeByAgent = new ConcurrentHashMap<>();

    /**
     * Constructs a {@code MemoAutoSync} coordinator with Pure DI.
     *
     * @param curatedMemoryStore hard-budgeted curated {@code MEMORY.md} store
     * @param memoryService warm-tier structured memory service
     * @param appContext application persistence context
     */
    public MemoAutoSync(
            CuratedMemoryStore curatedMemoryStore,
            MemoryService memoryService,
            AppContext appContext) {
        this.curatedMemoryStore =
                Objects.requireNonNull(curatedMemoryStore, "curatedMemoryStore must not be null");
        this.memoryService =
                Objects.requireNonNull(memoryService, "memoryService must not be null");
        this.appContext = Objects.requireNonNull(appContext, "appContext must not be null");
        this.executor =
                Executors.newSingleThreadExecutor(
                        r -> {
                            Thread t = new Thread(r, "emailclaw-memo-autosync");
                            t.setDaemon(true);
                            return t;
                        });
        LOGGER.info("MemoAutoSync initialization completed (merge & compact mode)");
    }

    /**
     * Synchronizes a post-compaction session summary into warm SQLite FTS5 and curated hot {@code
     * MEMORY.md} using deterministic merge/compact rules.
     *
     * @param agentId agent identifier
     * @param summary current session compaction summary
     * @param projectId project identifier (non-null)
     */
    public void syncSummary(String agentId, String summary, String projectId) {
        syncSummary(agentId, summary, projectId, null, null);
    }

    /**
     * Synchronizes a post-compaction session summary and any newly flushed daily ledger entries into
     * warm SQLite FTS5 and curated hot {@code MEMORY.md}, optionally dispatching LLM semantic
     * consolidation when a provider and model are available.
     *
     * @param agentId agent identifier
     * @param summary current session compaction summary
     * @param projectId project identifier (non-null)
     * @param provider optional model provider for LLM consolidation
     * @param modelId optional model ID for LLM consolidation
     */
    public void syncSummary(
            String agentId,
            String summary,
            String projectId,
            ProviderInfo provider,
            String modelId) {
        if (agentId == null || agentId.isBlank()) {
            return;
        }
        String normalizedSummary = summary != null ? summary.strip() : "";
        String scopeKey = agentId + "|" + projectId;
        boolean summaryChanged =
                !normalizedSummary.isEmpty()
                        && !normalizedSummary.equals(lastSyncedByScope.get(scopeKey));

        Path dailyFile =
                appContext
                        .workspaceFor(agentId)
                        .toAbsolutePath()
                        .normalize()
                        .resolve("memory")
                        .resolve(LocalDate.now() + ".md");
        long dailyMtime = readModifiedMillis(dailyFile);
        boolean dailyChanged =
                dailyMtime > 0
                        && !Long.valueOf(dailyMtime)
                                .equals(lastDailyLedgerMtimeByAgent.get(agentId));

        if (!summaryChanged && !dailyChanged) {
            return;
        }

        if (summaryChanged) {
            lastSyncedByScope.put(scopeKey, normalizedSummary);
        }
        if (dailyChanged) {
            lastDailyLedgerMtimeByAgent.put(agentId, dailyMtime);
        }

        String dailyExcerpt = dailyChanged ? readDailyTail(dailyFile) : "";
        StringBuilder digest = new StringBuilder();
        if (!normalizedSummary.isEmpty()) {
            digest.append(normalizedSummary);
        }
        if (!dailyExcerpt.isEmpty()) {
            if (!digest.isEmpty()) {
                digest.append("\n");
            }
            digest.append(dailyExcerpt);
        }
        String digestStr = digest.toString().strip();
        if (digestStr.isEmpty()) {
            return;
        }

        String warmContent =
                !normalizedSummary.isEmpty()
                        ? truncateToWarmLimit(normalizedSummary)
                        : truncateToWarmLimit(dailyExcerpt);
        if (!warmContent.isEmpty()) {
            memoryService.saveBoundedNoteDirect(
                    agentId, COMPACTION_NOTE_KEY, warmContent, MemoryScope.PROJECT, projectId);
        }

        if (provider != null && modelId != null && !modelId.isBlank()) {
            executor.execute(
                    () -> {
                        try {
                            Model model =
                                    DialecticUserModelingService.buildChatModel(provider, modelId);
                            curatedMemoryStore.mergeCompactionSummary(
                                    agentId, digestStr, model, MemoryChangeSource.COMPACTION_SYNC);
                        } catch (Exception e) {
                            LOGGER.log(
                                    Level.WARNING,
                                    "Async LLM compaction merge failed, falling back"
                                            + " deterministically: agent="
                                            + agentId,
                                    e);
                            curatedMemoryStore.mergeCompactionSummary(
                                    agentId, digestStr, null, MemoryChangeSource.COMPACTION_SYNC);
                        }
                    });
        } else {
            curatedMemoryStore.mergeCompactionSummary(
                    agentId, digestStr, null, MemoryChangeSource.COMPACTION_SYNC);
        }
        LOGGER.log(
                Level.INFO,
                "Synchronized compaction digest for agent={0}, project={1}",
                new Object[] {agentId, projectId});
    }

    @Override
    public void close() {
        executor.shutdownNow();
        LOGGER.info("MemoAutoSync shut down");
    }

    private static long readModifiedMillis(Path path) {
        if (!Files.isRegularFile(path)) {
            return 0L;
        }
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    private static String readDailyTail(Path path) {
        try {
            String raw = Files.readString(path, StandardCharsets.UTF_8).strip();
            if (raw.length() <= DAILY_LEDGER_EXCERPT_LIMIT) {
                return raw;
            }
            return raw.substring(raw.length() - DAILY_LEDGER_EXCERPT_LIMIT);
        } catch (IOException e) {
            LOGGER.log(Level.FINE, "Failed to read daily flush ledger: " + path, e);
            return "";
        }
    }

    private static String truncateToWarmLimit(String text) {
        String stripped = text == null ? "" : text.strip();
        if (stripped.length() <= MemoryService.MAX_NOTE_CONTENT_CHARS) {
            return stripped;
        }
        return stripped.substring(0, MemoryService.MAX_NOTE_CONTENT_CHARS - 3) + "...";
    }
}
