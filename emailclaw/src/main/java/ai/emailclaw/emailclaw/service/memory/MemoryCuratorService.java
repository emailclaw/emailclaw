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

import ai.emailclaw.emailclaw.model.AgentInfo;
import ai.emailclaw.emailclaw.model.ProviderInfo;
import ai.emailclaw.emailclaw.service.ProviderService;
import ai.emailclaw.emailclaw.service.orchestrator.ModelRoutingService;
import ai.emailclaw.emailclaw.service.orchestrator.ResolvedExecutionPlan.ResolvedModelSpec;
import ai.emailclaw.emailclaw.storage.AppContext;
import ai.emailclaw.emailclaw.storage.sqlite.SqliteMemoryRepository;
import ai.emailclaw.emailclaw.util.DateTimeUtils;
import io.agentscope.core.model.Model;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Symmetric background Memory Curator Service complementing {@code EmailclawSkillCuratorService}
 * across all three Hermes cognitive memory layers.
 *
 * <p>Periodically sweeps every agent workspace to keep long-term memory dense and non-bloated:
 * <ol>
 *   <li><b>Warm-tier note archiving</b>: Archives low-access {@code memory_notes} inactive past
 *       {@value #DEFAULT_STALE_NOTE_DAYS} days and removes them from {@code memory_notes_fts}.</li>
 *   <li><b>User-model dialectic decay</b>: Decays unreinforced {@code dialectic_claims} past
 *       {@value #DEFAULT_CLAIM_DECAY_DAYS} days, archives claims falling below confidence {@value
 *       #DEFAULT_CLAIM_ARCHIVE_CONFIDENCE}, and enforces the active claim cap.</li>
 *   <li><b>Hot-tier curated compaction</b>: Compacts {@code MEMORY.md} whenever it overflows its
 *       hard character budget or reaches &ge; {@value #CURATED_COMPACT_TRIGGER_PERCENT}% with an
 *       active LLM model.</li>
 * </ol>
 */
public class MemoryCuratorService implements AutoCloseable {

    private static final Logger LOGGER = Logger.getLogger(MemoryCuratorService.class.getName());

    /** Inactivity window (days) before low-access memory notes are archived. */
    public static final int DEFAULT_STALE_NOTE_DAYS = 30;

    /** Minimum recall hits required to protect an inactive warm note from archiving. */
    public static final int DEFAULT_MIN_NOTE_ACCESS_TO_PROTECT = 2;

    /** Inactivity window (days) before unreinforced dialectic claims undergo confidence decay. */
    public static final int DEFAULT_CLAIM_DECAY_DAYS = 21;

    /** Multiplicative decay factor applied to stale unreinforced dialectic claims. */
    public static final double DEFAULT_CLAIM_DECAY_FACTOR = 0.85;

    /** Confidence threshold below which decayed dialectic claims transition to {@code ARCHIVED}. */
    public static final double DEFAULT_CLAIM_ARCHIVE_CONFIDENCE = 0.35;

    /** Curated memory utilization percentage that triggers proactive LLM compaction. */
    public static final int CURATED_COMPACT_TRIGGER_PERCENT = 90;

    private static final long MILLIS_PER_DAY = 86_400_000L;

    /**
     * Immutable summary report emitted after curating a single agent workspace.
     *
     * @param agentId agent identifier
     * @param archivedStaleNotes warm-tier notes moved to {@code ARCHIVED}
     * @param decayedClaims Layer 3 claims whose confidence was decayed
     * @param archivedClaims Layer 3 claims moved to {@code ARCHIVED}
     * @param activeClaimsRemaining surviving active claims
     * @param curatedMemoryCompacted whether {@code MEMORY.md} compaction ran
     * @param curatedBudgetAfter post-curation {@code MEMORY.md} budget status
     */
    public record MemoryCurationReport(
            String agentId,
            int archivedStaleNotes,
            int decayedClaims,
            int archivedClaims,
            int activeClaimsRemaining,
            boolean curatedMemoryCompacted,
            CuratedMemoryStore.MemoryBudgetStatus curatedBudgetAfter) {}

    private final AppContext appContext;
    private final SqliteMemoryRepository memoryRepository;
    private final CuratedMemoryStore curatedMemoryStore;
    private final DialecticUserModelingService dialecticUserModelingService;
    private final ProviderService providerService;
    private final ModelRoutingService modelRoutingService;
    private final ScheduledExecutorService scheduler;

    /**
     * Constructs and starts the background Memory Curator daemon with Pure DI.
     *
     * @param appContext application persistence context
     * @param memoryRepository warm-tier SQLite memory repository
     * @param curatedMemoryStore hot-tier curated {@code MEMORY.md} store
     * @param dialecticUserModelingService Layer 3 dialectic user modeling service
     * @param providerService model provider service
     */
    public MemoryCuratorService(
            AppContext appContext,
            SqliteMemoryRepository memoryRepository,
            CuratedMemoryStore curatedMemoryStore,
            DialecticUserModelingService dialecticUserModelingService,
            ProviderService providerService) {
        this(
                appContext,
                memoryRepository,
                curatedMemoryStore,
                dialecticUserModelingService,
                providerService,
                null,
                true);
    }

    public MemoryCuratorService(
            AppContext appContext,
            SqliteMemoryRepository memoryRepository,
            CuratedMemoryStore curatedMemoryStore,
            DialecticUserModelingService dialecticUserModelingService,
            ProviderService providerService,
            ModelRoutingService modelRoutingService) {
        this(
                appContext,
                memoryRepository,
                curatedMemoryStore,
                dialecticUserModelingService,
                providerService,
                modelRoutingService,
                true);
    }

    public MemoryCuratorService(
            AppContext appContext,
            SqliteMemoryRepository memoryRepository,
            CuratedMemoryStore curatedMemoryStore,
            DialecticUserModelingService dialecticUserModelingService,
            ProviderService providerService,
            boolean startScheduler) {
        this(
                appContext,
                memoryRepository,
                curatedMemoryStore,
                dialecticUserModelingService,
                providerService,
                null,
                startScheduler);
    }

    public MemoryCuratorService(
            AppContext appContext,
            SqliteMemoryRepository memoryRepository,
            CuratedMemoryStore curatedMemoryStore,
            DialecticUserModelingService dialecticUserModelingService,
            ProviderService providerService,
            ModelRoutingService modelRoutingService,
            boolean startScheduler) {
        this.appContext = Objects.requireNonNull(appContext, "appContext must not be null");
        this.memoryRepository =
                Objects.requireNonNull(memoryRepository, "memoryRepository must not be null");
        this.curatedMemoryStore =
                Objects.requireNonNull(curatedMemoryStore, "curatedMemoryStore must not be null");
        this.dialecticUserModelingService =
                Objects.requireNonNull(
                        dialecticUserModelingService,
                        "dialecticUserModelingService must not be null");
        this.providerService = providerService;
        this.modelRoutingService = modelRoutingService;
        if (startScheduler) {
            this.scheduler =
                    Executors.newSingleThreadScheduledExecutor(
                            r -> {
                                Thread t = new Thread(r, "emailclaw-memory-curator-daemon");
                                t.setDaemon(true);
                                return t;
                            });
            this.scheduler.scheduleWithFixedDelay(this::curateAllAgents, 15, 360, TimeUnit.MINUTES);
            LOGGER.info("MemoryCuratorService initialized and scheduled background sweeps");
        } else {
            this.scheduler = null;
            LOGGER.info("MemoryCuratorService initialized in on-demand mode");
        }
    }

    /**
     * Runs memory curation across all configured agents.
     */
    public void curateAllAgents() {
        LOGGER.info("Starting scheduled Hermes MemoryCurator sweep across all agents");
        long now = DateTimeUtils.currentTimeMillis();
        for (AgentInfo agent : appContext.loadAgents()) {
            try {
                Model model = resolveAgentModel(agent);
                curateAgent(agent.getId(), now, model);
            } catch (Exception e) {
                LOGGER.log(Level.WARNING, "Memory curation failed for agent: " + agent.getId(), e);
            }
        }
    }

    /**
     * Runs all three memory curation phases synchronously for a single agent.
     *
     * @param agentId agent identifier
     * @param nowEpochMs reference timestamp in epoch millis
     * @param optionalModel optional LLM model for semantic {@code MEMORY.md} compaction
     * @return {@link MemoryCurationReport} summarizing actions taken
     */
    public MemoryCurationReport curateAgent(String agentId, long nowEpochMs, Model optionalModel) {
        long staleNoteCutoff = nowEpochMs - (long) DEFAULT_STALE_NOTE_DAYS * MILLIS_PER_DAY;
        int archivedNotes =
                memoryRepository.archiveStaleNotes(
                        agentId, staleNoteCutoff, DEFAULT_MIN_NOTE_ACCESS_TO_PROTECT);

        DialecticUserModelingService.ClaimCurationStats claimStats =
                dialecticUserModelingService.curateClaims(
                        agentId,
                        nowEpochMs,
                        DEFAULT_CLAIM_DECAY_DAYS,
                        DEFAULT_CLAIM_DECAY_FACTOR,
                        DEFAULT_CLAIM_ARCHIVE_CONFIDENCE);

        CuratedMemoryStore.MemoryBudgetStatus before = curatedMemoryStore.getBudgetStatus(agentId);
        boolean compacted = false;
        if (before.usedChars() > before.maxChars()
                || (before.percentUsed() >= CURATED_COMPACT_TRIGGER_PERCENT
                        && optionalModel != null)) {
            curatedMemoryStore.compactCuratedMemory(
                    agentId, optionalModel, MemoryChangeSource.MEMORY_CURATOR);
            compacted = true;
        }
        CuratedMemoryStore.MemoryBudgetStatus after = curatedMemoryStore.getBudgetStatus(agentId);

        MemoryCurationReport report =
                new MemoryCurationReport(
                        agentId,
                        archivedNotes,
                        claimStats.decayedCount(),
                        claimStats.archivedCount(),
                        claimStats.activeRemaining(),
                        compacted,
                        after);
        LOGGER.log(
                Level.INFO,
                "MemoryCurator completed for agent={0}: archivedNotes={1}, decayedClaims={2},"
                        + " archivedClaims={3}, activeClaims={4}, compacted={5},"
                        + " curatedChars={6}/{7}",
                new Object[] {
                    agentId,
                    report.archivedStaleNotes(),
                    report.decayedClaims(),
                    report.archivedClaims(),
                    report.activeClaimsRemaining(),
                    report.curatedMemoryCompacted(),
                    after.usedChars(),
                    after.maxChars()
                });
        return report;
    }

    @Override
    public void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        LOGGER.info("MemoryCuratorService shut down");
    }

    Model resolveAgentModel(AgentInfo agent) {
        if (modelRoutingService != null) {
            ResolvedModelSpec aux = modelRoutingService.resolveAuxiliaryModel(agent).orElse(null);
            if (aux != null && aux.provider() != null && !aux.modelId().isBlank()) {
                LOGGER.log(
                        Level.FINE,
                        "Routing MemoryCurator LLM call for agent={0} to Executor model={1}/{2}",
                        new Object[] {
                            agent != null ? agent.getId() : "null", aux.providerId(), aux.modelId()
                        });
                return DialecticUserModelingService.buildChatModel(aux.provider(), aux.modelId());
            }
        }
        if (providerService == null
                || agent == null
                || agent.getProviderId() == null
                || agent.getModelId() == null
                || agent.getModelId().isBlank()) {
            return null;
        }
        ProviderInfo provider = providerService.getById(agent.getProviderId()).orElse(null);
        if (provider == null) {
            return null;
        }
        return DialecticUserModelingService.buildChatModel(provider, agent.getModelId());
    }
}
