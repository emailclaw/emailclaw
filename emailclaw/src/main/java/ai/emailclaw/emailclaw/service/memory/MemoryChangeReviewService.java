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

import ai.emailclaw.emailclaw.model.AgentConfiguration;
import ai.emailclaw.emailclaw.storage.AppContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Orchestrates user approval, editing, rejection, and replay of staged Hermes long-term memory
 * change proposals across Layer 2 Hot ({@code MEMORY.md}), Layer 2 Warm ({@code memory_notes}), and
 * Layer 3 User Model ({@code USER.md} / {@code PROFILE.md} / {@code dialectic_claims}).
 */
public class MemoryChangeReviewService {

    private static final Logger LOGGER =
            Logger.getLogger(MemoryChangeReviewService.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Immutable outcome of approving or rejecting a single proposal.
     *
     * @param success whether the decision committed cleanly
     * @param proposalId resolved proposal ID
     * @param status resulting status ({@code APPROVED}, {@code REJECTED}, or {@code PENDING} on
     *     failure)
     * @param message descriptive outcome for UI/CLI display
     */
    public record ReviewDecisionResult(
            boolean success, String proposalId, MemoryChangeStatus status, String message) {}

    private final MemoryChangeProposalQueue proposalQueue;
    private final CuratedMemoryStore curatedMemoryStore;
    private final MemoryService memoryService;
    private final DialecticUserModelingService dialecticService;
    private final AppContext appContext;
    private final CopyOnWriteArrayList<Consumer<String>> memoryCommittedListeners =
            new CopyOnWriteArrayList<>();

    /**
     * Constructs the memory change review service using Pure DI.
     */
    public MemoryChangeReviewService(
            MemoryChangeProposalQueue proposalQueue,
            CuratedMemoryStore curatedMemoryStore,
            MemoryService memoryService,
            DialecticUserModelingService dialecticService,
            AppContext appContext) {
        this.proposalQueue =
                Objects.requireNonNull(proposalQueue, "proposalQueue must not be null");
        this.curatedMemoryStore =
                Objects.requireNonNull(curatedMemoryStore, "curatedMemoryStore must not be null");
        this.memoryService =
                Objects.requireNonNull(memoryService, "memoryService must not be null");
        this.dialecticService =
                Objects.requireNonNull(dialecticService, "dialecticService must not be null");
        this.appContext = Objects.requireNonNull(appContext, "appContext must not be null");
        LOGGER.info("MemoryChangeReviewService initialized");
    }

    public void addProposalListener(Consumer<MemoryChangeProposal> listener) {
        proposalQueue.addProposalListener(listener);
    }

    public void removeProposalListener(Consumer<MemoryChangeProposal> listener) {
        proposalQueue.removeProposalListener(listener);
    }

    public void addQueueChangedListener(Runnable listener) {
        proposalQueue.addQueueChangedListener(listener);
    }

    public void removeQueueChangedListener(Runnable listener) {
        proposalQueue.removeQueueChangedListener(listener);
    }

    /** Registers a listener invoked after an approved change commits for an {@code agentId}. */
    public void addMemoryCommittedListener(Consumer<String> agentIdListener) {
        if (agentIdListener != null) {
            memoryCommittedListeners.add(agentIdListener);
        }
    }

    public void setForceStagingEnabled(boolean enabled) {
        proposalQueue.setForceStagingEnabled(enabled);
    }

    public List<MemoryChangeProposal> listPending() {
        return proposalQueue.listPending();
    }

    public List<MemoryChangeProposal> listPendingForAgent(String agentId) {
        return proposalQueue.listPendingForAgent(agentId);
    }

    public int countPending() {
        return proposalQueue.countPending();
    }

    public Optional<MemoryChangeProposal> findByIdOrPrefix(String idOrPrefix) {
        return proposalQueue.findByIdOrPrefix(idOrPrefix);
    }

    public List<MemoryChangeProposal> listRecentHistory(int limit) {
        return proposalQueue.listRecentHistory(limit);
    }

    /** Returns whether {@code agentId} currently requires human review of memory mutations. */
    public boolean isReviewRequiredForAgent(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return true;
        }
        return appContext.loadAgentConfig(agentId).isMemoryReviewRequired();
    }

    /** Persists the per-agent {@code memoryReviewRequired} setting. */
    public void setReviewRequiredForAgent(String agentId, boolean required) {
        if (agentId == null || agentId.isBlank()) {
            return;
        }
        AgentConfiguration config = appContext.loadAgentConfig(agentId);
        config.setMemoryReviewRequired(required);
        appContext.saveAgentConfig(agentId, config);
        LOGGER.log(
                Level.INFO,
                "Updated memoryReviewRequired={0} for agent={1}",
                new Object[] {required, agentId});
    }

    /**
     * Approves and commits a pending proposal using either its semantic delta (when unedited, so
     * batch approvals compose without lost updates) or user-edited proposed text.
     */
    public ReviewDecisionResult approveProposal(String proposalId, String editedAfterContent) {
        Optional<MemoryChangeProposal> found = proposalQueue.findByIdOrPrefix(proposalId);
        if (found.isEmpty()) {
            return new ReviewDecisionResult(
                    false,
                    proposalId,
                    MemoryChangeStatus.PENDING,
                    "Proposal not found: " + proposalId);
        }
        MemoryChangeProposal proposal = found.get();
        if (proposal.status() != MemoryChangeStatus.PENDING) {
            return new ReviewDecisionResult(
                    false,
                    proposal.id(),
                    proposal.status(),
                    "Proposal is already " + proposal.status() + ".");
        }

        boolean userEdited =
                editedAfterContent != null && !editedAfterContent.equals(proposal.afterContent());
        String finalAfter = userEdited ? editedAfterContent : proposal.afterContent();

        try {
            ReviewDecisionResult commitResult =
                    switch (proposal.memoryTier()) {
                        case CURATED_MEMORY ->
                                commitCuratedProposal(proposal, userEdited, finalAfter);
                        case PROJECT_NOTE ->
                                commitProjectNoteProposal(proposal, userEdited, finalAfter);
                        case USER_MODEL ->
                                commitUserModelProposal(proposal, userEdited, finalAfter);
                    };
            if (!commitResult.success()) {
                return commitResult;
            }
            proposalQueue.markResolved(proposal.id(), MemoryChangeStatus.APPROVED, finalAfter);
            curatedMemoryStore.invalidateAgentSnapshots(proposal.agentId());
            notifyCommitted(proposal.agentId());
            LOGGER.log(
                    Level.INFO,
                    "Approved and committed memory proposal id={0}, agent={1}, tier={2},"
                            + " edited={3}",
                    new Object[] {
                        proposal.shortId(), proposal.agentId(), proposal.memoryTier(), userEdited
                    });
            return new ReviewDecisionResult(
                    true, proposal.id(), MemoryChangeStatus.APPROVED, commitResult.message());
        } catch (Exception e) {
            LOGGER.log(
                    Level.WARNING, "Failed to commit approved memory proposal " + proposal.id(), e);
            return new ReviewDecisionResult(
                    false,
                    proposal.id(),
                    MemoryChangeStatus.PENDING,
                    "Failed to apply proposal: " + e.getMessage());
        }
    }

    /** Rejects a pending proposal without modifying persistent memory. */
    public ReviewDecisionResult rejectProposal(String proposalId) {
        Optional<MemoryChangeProposal> found = proposalQueue.findByIdOrPrefix(proposalId);
        if (found.isEmpty()) {
            return new ReviewDecisionResult(
                    false,
                    proposalId,
                    MemoryChangeStatus.PENDING,
                    "Proposal not found: " + proposalId);
        }
        MemoryChangeProposal proposal = found.get();
        if (proposal.status() != MemoryChangeStatus.PENDING) {
            return new ReviewDecisionResult(
                    false,
                    proposal.id(),
                    proposal.status(),
                    "Proposal is already " + proposal.status() + ".");
        }
        proposalQueue.markResolved(
                proposal.id(), MemoryChangeStatus.REJECTED, proposal.afterContent());
        LOGGER.log(
                Level.INFO,
                "Rejected memory proposal id={0}, agent={1}, tier={2}",
                new Object[] {proposal.shortId(), proposal.agentId(), proposal.memoryTier()});
        return new ReviewDecisionResult(
                true,
                proposal.id(),
                MemoryChangeStatus.REJECTED,
                "Rejected proposal " + proposal.shortId() + ".");
    }

    /** Approves a list of proposals sequentially so semantic deltas compose cleanly. */
    public List<ReviewDecisionResult> approveProposals(List<String> proposalIds) {
        List<ReviewDecisionResult> results = new ArrayList<>();
        if (proposalIds == null) {
            return results;
        }
        for (String id : proposalIds) {
            results.add(approveProposal(id, null));
        }
        return results;
    }

    /** Rejects a list of proposals sequentially. */
    public List<ReviewDecisionResult> rejectProposals(List<String> proposalIds) {
        List<ReviewDecisionResult> results = new ArrayList<>();
        if (proposalIds == null) {
            return results;
        }
        for (String id : proposalIds) {
            results.add(rejectProposal(id));
        }
        return results;
    }

    private ReviewDecisionResult commitCuratedProposal(
            MemoryChangeProposal proposal, boolean userEdited, String finalAfter) {
        CuratedMemoryStore.MutationResult res;
        if (userEdited) {
            res = curatedMemoryStore.applyApprovedMarkdown(proposal.agentId(), finalAfter);
        } else {
            JsonNode payload = parseJson(proposal.payloadJson());
            String op = payload.path("op").asText("");
            res =
                    switch (op) {
                        case "ADD" ->
                                curatedMemoryStore.addEntryDirect(
                                        proposal.agentId(), payload.path("fact").asText(""));
                        case "REPLACE" ->
                                curatedMemoryStore.replaceEntryDirect(
                                        proposal.agentId(),
                                        payload.path("oldText").asText(""),
                                        payload.path("newText").asText(""));
                        case "REMOVE" ->
                                curatedMemoryStore.removeEntryDirect(
                                        proposal.agentId(), payload.path("oldText").asText(""));
                        case "COMPACT" ->
                                curatedMemoryStore.applyApprovedCompaction(
                                        proposal.agentId(),
                                        proposal.beforeContent(),
                                        proposal.afterContent());
                        default ->
                                curatedMemoryStore.applyApprovedMarkdown(
                                        proposal.agentId(), finalAfter);
                    };
        }
        return new ReviewDecisionResult(
                res.success(),
                proposal.id(),
                res.success() ? MemoryChangeStatus.APPROVED : MemoryChangeStatus.PENDING,
                res.message());
    }

    private ReviewDecisionResult commitProjectNoteProposal(
            MemoryChangeProposal proposal, boolean userEdited, String finalAfter) {
        JsonNode payload = parseJson(proposal.payloadJson());
        String op = payload.path("op").asText("SAVE");
        String scopeName = payload.path("scope").asText(MemoryScope.PROJECT.name());
        MemoryScope scope = MemoryScope.valueOf(scopeName);
        String projectId =
                payload.hasNonNull("projectId")
                        ? payload.path("projectId").asText("")
                        : proposal.projectId();
        String key = payload.path("key").asText(proposal.targetKey());

        MemoryService.MemoryNoteMutationResult res;
        if (userEdited) {
            if (proposal.action() == MemoryChangeAction.REMOVE && finalAfter.isBlank()) {
                res =
                        memoryService.removeBoundedNoteDirect(
                                proposal.agentId(), key, scope, projectId);
            } else {
                res =
                        memoryService.saveBoundedNoteDirect(
                                proposal.agentId(), key, finalAfter, scope, projectId);
            }
        } else {
            res =
                    switch (op) {
                        case "REPLACE" ->
                                memoryService.replaceInNoteDirect(
                                        proposal.agentId(),
                                        key,
                                        payload.path("oldText").asText(""),
                                        payload.path("content").asText(""),
                                        scope,
                                        projectId);
                        case "REMOVE" ->
                                memoryService.removeBoundedNoteDirect(
                                        proposal.agentId(), key, scope, projectId);
                        default ->
                                memoryService.saveBoundedNoteDirect(
                                        proposal.agentId(),
                                        key,
                                        payload.path("content").asText(finalAfter),
                                        scope,
                                        projectId);
                    };
        }
        return new ReviewDecisionResult(
                res.success(),
                proposal.id(),
                res.success() ? MemoryChangeStatus.APPROVED : MemoryChangeStatus.PENDING,
                res.message());
    }

    private ReviewDecisionResult commitUserModelProposal(
            MemoryChangeProposal proposal, boolean userEdited, String finalAfter) {
        if (proposal.action() == MemoryChangeAction.DIALECTIC_UPDATE) {
            String userOverride = null;
            String agentOverride = null;
            if (userEdited) {
                String[] parts = DialecticUserModelingService.parseCombinedPeerSnapshot(finalAfter);
                userOverride = parts[0];
                agentOverride = parts[1];
                if (userOverride.length() > DialecticUserModelingService.USER_PEER_CHAR_BUDGET) {
                    return budgetError(
                            proposal.id(),
                            "USER.md",
                            userOverride.length(),
                            DialecticUserModelingService.USER_PEER_CHAR_BUDGET);
                }
                if (agentOverride.length() > DialecticUserModelingService.AGENT_PEER_CHAR_BUDGET) {
                    return budgetError(
                            proposal.id(),
                            "PROFILE.md",
                            agentOverride.length(),
                            DialecticUserModelingService.AGENT_PEER_CHAR_BUDGET);
                }
            }
            dialecticService.applySynthesisResultDirect(
                    proposal.agentId(),
                    proposal.sessionId(),
                    proposal.payloadJson(),
                    userOverride,
                    agentOverride);
            return new ReviewDecisionResult(
                    true,
                    proposal.id(),
                    MemoryChangeStatus.APPROVED,
                    "Applied dialectic user model update.");
        }

        JsonNode payload = parseJson(proposal.payloadJson());
        String op = payload.path("op").asText("");
        if ("CURATOR_ARCHIVE".equals(op)) {
            List<String> archiveIds = new ArrayList<>();
            JsonNode arr = payload.path("archiveIds");
            if (arr.isArray()) {
                for (JsonNode n : arr) {
                    archiveIds.add(n.asText());
                }
            }
            Map<String, Double> decayedMap = new LinkedHashMap<>();
            JsonNode decayed = payload.path("decayedMap");
            if (decayed.isObject()) {
                decayed.properties()
                        .forEach(
                                entry ->
                                        decayedMap.put(
                                                entry.getKey(), entry.getValue().asDouble()));
            }
            String userOverride = null;
            String agentOverride = null;
            if (userEdited) {
                String[] parts = DialecticUserModelingService.parseCombinedPeerSnapshot(finalAfter);
                userOverride = parts[0];
                agentOverride = parts[1];
            }
            DialecticUserModelingService.ClaimCurationStats stats =
                    dialecticService.applyApprovedClaimCurationDirect(
                            proposal.agentId(),
                            archiveIds,
                            decayedMap,
                            payload.path("nowEpochMs").asLong(System.currentTimeMillis()),
                            userOverride,
                            agentOverride);
            return new ReviewDecisionResult(
                    true,
                    proposal.id(),
                    MemoryChangeStatus.APPROVED,
                    "Archived " + stats.archivedCount() + " dialectic claim(s).");
        }

        if (userEdited) {
            DialecticUserModelingService.DialecticClaimMutationResult res =
                    dialecticService.applyApprovedUserMarkdownOverride(
                            proposal.agentId(),
                            finalAfter,
                            proposal.targetKey(),
                            proposal.sessionId());
            return new ReviewDecisionResult(
                    res.success(),
                    proposal.id(),
                    res.success() ? MemoryChangeStatus.APPROVED : MemoryChangeStatus.PENDING,
                    res.message());
        }

        DialecticUserModelingService.DialecticClaimMutationResult res =
                switch (op) {
                    case "EXPLICIT_REMOVE" ->
                            dialecticService.removeExplicitUserPreferenceDirect(
                                    proposal.agentId(),
                                    payload.path("keyOrText").asText(proposal.targetKey()));
                    default ->
                            dialecticService.recordExplicitUserPreferenceDirect(
                                    proposal.agentId(),
                                    payload.path("key").asText(proposal.targetKey()),
                                    payload.path("content").asText(""),
                                    payload.path("sessionId").asText(proposal.sessionId()));
                };
        return new ReviewDecisionResult(
                res.success(),
                proposal.id(),
                res.success() ? MemoryChangeStatus.APPROVED : MemoryChangeStatus.PENDING,
                res.message());
    }

    private static ReviewDecisionResult budgetError(
            String proposalId, String label, int length, int limit) {
        return new ReviewDecisionResult(
                false,
                proposalId,
                MemoryChangeStatus.PENDING,
                "REJECTED: Edited "
                        + label
                        + " exceeds hard budget ("
                        + length
                        + "/"
                        + limit
                        + " chars).");
    }

    private void notifyCommitted(String agentId) {
        for (Consumer<String> listener : memoryCommittedListeners) {
            try {
                listener.accept(agentId);
            } catch (Exception e) {
                LOGGER.log(Level.FINE, "Memory-committed listener failed (ignored)", e);
            }
        }
    }

    private static JsonNode parseJson(String json) {
        try {
            return MAPPER.readTree(json == null || json.isBlank() ? "{}" : json);
        } catch (Exception e) {
            return MAPPER.createObjectNode();
        }
    }
}
