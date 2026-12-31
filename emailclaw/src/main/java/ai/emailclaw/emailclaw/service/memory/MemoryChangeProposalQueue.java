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
import ai.emailclaw.emailclaw.storage.sqlite.SqliteMemoryChangeProposalRepository;
import ai.emailclaw.emailclaw.util.DateTimeUtils;
import ai.emailclaw.emailclaw.util.UuidUtils;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Durable staging queue and observer hub for Hermes long-term memory change proposals.
 *
 * <p>Memory stores stage changes here instead of mutating persistent storage only when an
 * interactive reviewer is registered (e.g., Desktop GUI {@code MainWindow}) or staging is
 * explicitly forced in tests, AND the owning agent's {@code memoryReviewRequired} setting is
 * enabled. Headless daemons and unit tests without a reviewer continue to auto-apply cleanly.
 */
public class MemoryChangeProposalQueue {

    private static final Logger LOGGER =
            Logger.getLogger(MemoryChangeProposalQueue.class.getName());
    private static final int DEFAULT_LIST_LIMIT = 200;

    private final SqliteMemoryChangeProposalRepository repository;
    private final AppContext appContext;
    private final CopyOnWriteArrayList<Consumer<MemoryChangeProposal>> proposalListeners =
            new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Runnable> queueChangedListeners =
            new CopyOnWriteArrayList<>();
    private final AtomicBoolean forceStagingEnabled = new AtomicBoolean(false);

    /**
     * Constructs a proposal queue using Pure DI.
     *
     * @param repository SQLite proposal repository
     * @param appContext application context providing per-agent review policy
     */
    public MemoryChangeProposalQueue(
            SqliteMemoryChangeProposalRepository repository, AppContext appContext) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.appContext = Objects.requireNonNull(appContext, "appContext must not be null");
        LOGGER.info("MemoryChangeProposalQueue initialized");
    }

    /** Registers a listener invoked whenever a new proposal is staged. */
    public void addProposalListener(Consumer<MemoryChangeProposal> listener) {
        if (listener != null) {
            proposalListeners.add(listener);
        }
    }

    /** Removes a previously registered proposal listener. */
    public void removeProposalListener(Consumer<MemoryChangeProposal> listener) {
        if (listener != null) {
            proposalListeners.remove(listener);
        }
    }

    /** Registers a listener invoked whenever pending queue contents change (stage or resolve). */
    public void addQueueChangedListener(Runnable listener) {
        if (listener != null) {
            queueChangedListeners.add(listener);
        }
    }

    /** Removes a previously registered queue-changed listener. */
    public void removeQueueChangedListener(Runnable listener) {
        if (listener != null) {
            queueChangedListeners.remove(listener);
        }
    }

    /** Enables or disables forced staging even when no UI listener is attached (for tests). */
    public void setForceStagingEnabled(boolean enabled) {
        forceStagingEnabled.set(enabled);
    }

    /** Returns {@code true} when an interactive reviewer is listening or staging is forced. */
    public boolean hasInteractiveReviewer() {
        return !proposalListeners.isEmpty() || forceStagingEnabled.get();
    }

    /**
     * Returns {@code true} when mutations for {@code agentId} should be staged for human review
     * instead of committing directly.
     */
    public boolean shouldRequireReview(String agentId) {
        if (!hasInteractiveReviewer() || agentId == null || agentId.isBlank()) {
            return false;
        }
        return appContext.loadAgentConfig(agentId).isMemoryReviewRequired();
    }

    /**
     * Persists a new {@code PENDING} proposal and notifies registered observers.
     *
     * @return the persisted {@link MemoryChangeProposal}
     */
    public MemoryChangeProposal stageProposal(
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
            String payloadJson) {
        long now = DateTimeUtils.currentTimeMillis();
        MemoryChangeProposal proposal =
                new MemoryChangeProposal(
                        UuidUtils.randomUUIDv7().toString(),
                        agentId,
                        projectId,
                        sessionId,
                        memoryTier,
                        source,
                        action,
                        targetKey,
                        summary,
                        rationale,
                        beforeContent,
                        afterContent,
                        payloadJson,
                        MemoryChangeStatus.PENDING,
                        now,
                        0L);
        repository.insert(proposal);
        LOGGER.log(
                Level.INFO,
                "Staged memory change proposal id={0}, agent={1}, tier={2}, source={3},"
                        + " action={4}, target={5}",
                new Object[] {
                    proposal.shortId(),
                    proposal.agentId(),
                    proposal.memoryTier(),
                    proposal.source(),
                    proposal.action(),
                    proposal.targetKey()
                });
        notifyProposalListeners(proposal);
        notifyQueueChanged();
        return proposal;
    }

    /** Lists all pending proposals ordered oldest-first. */
    public List<MemoryChangeProposal> listPending() {
        return repository.listByStatus(MemoryChangeStatus.PENDING, DEFAULT_LIST_LIMIT);
    }

    /** Lists pending proposals for a specific agent ordered oldest-first. */
    public List<MemoryChangeProposal> listPendingForAgent(String agentId) {
        return repository.listByAgentAndStatus(
                agentId, MemoryChangeStatus.PENDING, DEFAULT_LIST_LIMIT);
    }

    /** Returns the total count of pending proposals across all agents. */
    public int countPending() {
        return repository.countByStatus(MemoryChangeStatus.PENDING);
    }

    /** Finds a proposal by exact ID. */
    public Optional<MemoryChangeProposal> findById(String id) {
        return repository.findById(id);
    }

    /** Finds a proposal by exact ID or unique short prefix. */
    public Optional<MemoryChangeProposal> findByIdOrPrefix(String idOrPrefix) {
        return repository.findByIdOrPrefix(idOrPrefix);
    }

    /** Lists recent proposals across all statuses up to {@code limit}. */
    public List<MemoryChangeProposal> listRecentHistory(int limit) {
        return repository.listRecent(limit);
    }

    /** Marks a proposal resolved ({@code APPROVED} or {@code REJECTED}) and notifies observers. */
    public void markResolved(String id, MemoryChangeStatus status, String finalAfterContent) {
        long now = DateTimeUtils.currentTimeMillis();
        repository.updateResolution(id, status, finalAfterContent, now);
        LOGGER.log(
                Level.INFO,
                "Resolved memory change proposal id={0}, status={1}",
                new Object[] {id.length() <= 8 ? id : id.substring(0, 8), status});
        notifyQueueChanged();
    }

    private void notifyProposalListeners(MemoryChangeProposal proposal) {
        for (Consumer<MemoryChangeProposal> listener : proposalListeners) {
            try {
                listener.accept(proposal);
            } catch (Exception e) {
                LOGGER.log(Level.WARNING, "Proposal listener failed (ignored)", e);
            }
        }
    }

    private void notifyQueueChanged() {
        for (Runnable listener : queueChangedListeners) {
            try {
                listener.run();
            } catch (Exception e) {
                LOGGER.log(Level.WARNING, "Queue-changed listener failed (ignored)", e);
            }
        }
    }
}
