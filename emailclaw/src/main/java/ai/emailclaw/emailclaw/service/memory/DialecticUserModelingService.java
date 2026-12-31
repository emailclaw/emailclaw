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
import ai.emailclaw.emailclaw.model.ModelInfo;
import ai.emailclaw.emailclaw.model.ProviderInfo;
import ai.emailclaw.emailclaw.service.ProviderRequestOptions;
import ai.emailclaw.emailclaw.service.orchestrator.ModelRoutingService;
import ai.emailclaw.emailclaw.service.orchestrator.ResolvedExecutionPlan.ResolvedModelSpec;
import ai.emailclaw.emailclaw.storage.AppContext;
import ai.emailclaw.emailclaw.storage.WorkspacePaths;
import ai.emailclaw.emailclaw.storage.sqlite.DatabaseManager;
import ai.emailclaw.emailclaw.util.DateTimeUtils;
import ai.emailclaw.emailclaw.util.UuidUtils;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Honcho-inspired Dual-Peer Dialectic User Modeling Service.
 *
 * <p>Implements the Hegelian {@code Thesis -> Antithesis -> Synthesis} loop after conversation
 * turns:
 * <ul>
 *   <li><b>Thesis</b>: Existing high-confidence claims about the User Peer (communication style,
 *       domain expertise, workflow habits, implicit goals, decision heuristics) and Agent Peer
 *       (collaboration contract).</li>
 *   <li><b>Antithesis</b>: Implicit and explicit behavioral signals observed in the latest
 *       conversation turn (e.g., user corrections, formatting requests, tone preferences, domain
 *       depth).</li>
 *   <li><b>Synthesis</b>: Context-conditioned resolution of contradictions, updated confidence
 *       scores, and prompt-cache friendly {@code USER.md} and {@code PROFILE.md} snapshot
 *       synthesis.</li>
 * </ul>
 */
public class DialecticUserModelingService implements AutoCloseable {

    private static final Logger LOGGER =
            Logger.getLogger(DialecticUserModelingService.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Hard character budget for {@code USER.md} injected into the system prompt. */
    public static final int USER_PEER_CHAR_BUDGET = 1500;

    /** Hard character budget for {@code PROFILE.md} injected into the system prompt. */
    public static final int AGENT_PEER_CHAR_BUDGET = 900;

    /** Hard cap on active dialectic claims per agent to prevent unbounded table growth. */
    public static final int MAX_ACTIVE_CLAIMS_PER_AGENT = 40;

    private static final long MILLIS_PER_DAY = 86_400_000L;

    private final DatabaseManager databaseManager;
    private final AppContext appContext;
    private final ModelRoutingService modelRoutingService;
    private final MemoryChangeProposalQueue proposalQueue;
    private final ExecutorService executor;

    /**
     * Constructs the Honcho Dialectic User Modeling Service with Pure DI.
     *
     * @param databaseManager SQLite database manager
     * @param appContext application persistence context
     */
    public DialecticUserModelingService(DatabaseManager databaseManager, AppContext appContext) {
        this(databaseManager, appContext, null, null);
    }

    public DialecticUserModelingService(
            DatabaseManager databaseManager,
            AppContext appContext,
            ModelRoutingService modelRoutingService) {
        this(databaseManager, appContext, modelRoutingService, null);
    }

    public DialecticUserModelingService(
            DatabaseManager databaseManager,
            AppContext appContext,
            ModelRoutingService modelRoutingService,
            MemoryChangeProposalQueue proposalQueue) {
        this.databaseManager =
                Objects.requireNonNull(databaseManager, "databaseManager must not be null");
        this.appContext = Objects.requireNonNull(appContext, "appContext must not be null");
        this.modelRoutingService = modelRoutingService;
        this.proposalQueue = proposalQueue;
        this.executor =
                Executors.newSingleThreadExecutor(
                        r -> {
                            Thread t = new Thread(r, "emailclaw-honcho-dialectic");
                            t.setDaemon(true);
                            return t;
                        });
        LOGGER.info("DialecticUserModelingService initialized (Honcho dual-peer modeling active)");
    }

    /**
     * Immutable representation of a context-conditioned dialectic claim.
     *
     * @param id unique claim ID (UUIDv7)
     * @param agentId agent identifier
     * @param peerType peer target ({@code USER} or {@code AGENT})
     * @param dimension behavioral dimension
     * @param thesisStatement synthesized claim statement
     * @param contextCondition situational condition under which the claim holds
     * @param confidence confidence score in {@code [0.0, 1.0]}
     * @param evidenceCount number of turns supporting this claim
     * @param contradictionCount number of antithesis revisions applied
     * @param updatedAt last update timestamp (epoch millis)
     */
    public record DialecticClaim(
            String id,
            String agentId,
            String peerType,
            String dimension,
            String thesisStatement,
            String contextCondition,
            double confidence,
            int evidenceCount,
            int contradictionCount,
            long updatedAt) {}

    /**
     * Immutable prompt-cache friendly Dual-Peer profile snapshot.
     *
     * @param agentId agent identifier
     * @param userPeerMarkdown synthesized User Peer profile markdown
     * @param agentPeerMarkdown synthesized Agent Peer collaboration contract markdown
     * @param version monotonically increasing snapshot version
     * @param updatedAt last update timestamp (epoch millis)
     */
    public record PeerSnapshot(
            String agentId,
            String userPeerMarkdown,
            String agentPeerMarkdown,
            int version,
            long updatedAt) {}

    /**
     * Immutable result of an explicit user preference mutation on Layer 3 User Model.
     *
     * @param success whether the mutation succeeded
     * @param message descriptive outcome including budget telemetry
     * @param usedChars character count of the resulting {@code USER.md} snapshot
     * @param maxChars hard character ceiling for {@code USER.md}
     */
    public record DialecticClaimMutationResult(
            boolean success, String message, int usedChars, int maxChars) {}

    /**
     * Immutable summary of a periodic Layer 3 dialectic claim curation sweep.
     *
     * @param decayedCount active claims whose confidence was decayed due to inactivity
     * @param archivedCount claims archived after dropping below threshold or exceeding capacity
     * @param activeRemaining remaining active claims after curation
     */
    public record ClaimCurationStats(int decayedCount, int archivedCount, int activeRemaining) {}

    /**
     * Enforces a hard character ceiling on rendered Markdown snapshots on complete-line
     * boundaries, truncating cleanly only when even a single line exceeds {@code maxChars}.
     *
     * @param markdown raw markdown snapshot
     * @param maxChars hard character limit
     * @return trimmed markdown guaranteed {@code <= maxChars} characters
     */
    public static String enforceMarkdownBudget(String markdown, int maxChars) {
        if (markdown == null || maxChars <= 0) {
            return "";
        }
        String stripped = markdown.strip();
        if (stripped.length() <= maxChars) {
            return stripped;
        }
        StringBuilder out = new StringBuilder();
        for (String line : stripped.split("\\R")) {
            if (line.isBlank() && out.isEmpty()) {
                continue;
            }
            int needed = out.isEmpty() ? line.length() : out.length() + 1 + line.length();
            if (needed > maxChars) {
                break;
            }
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append(line);
        }
        if (out.isEmpty()) {
            if (maxChars <= 3) {
                return stripped.substring(0, maxChars);
            }
            return stripped.substring(0, maxChars - 3) + "...";
        }
        return out.toString();
    }

    /**
     * Asynchronously schedules a post-turn dialectic reasoning pass using the agent's configured
     * provider and model.
     *
     * @param agent current agent info
     * @param provider model provider info
     * @param modelId active model ID
     * @param sessionId session ID
     * @param userMessage user input text from the completed turn
     * @param assistantMessage assistant response text from the completed turn
     */
    public void schedulePostTurnDialecticPass(
            AgentInfo agent,
            ProviderInfo provider,
            String modelId,
            String sessionId,
            String userMessage,
            String assistantMessage) {
        if (agent == null || userMessage == null || userMessage.strip().length() < 10) {
            return;
        }
        Model resolvedModel = resolveDialecticModel(agent, provider, modelId);
        if (resolvedModel == null) {
            return;
        }
        executor.submit(
                () -> {
                    try {
                        runDialecticSynthesis(
                                agent.getId(),
                                sessionId,
                                userMessage,
                                assistantMessage,
                                resolvedModel);
                    } catch (Exception e) {
                        LOGGER.log(
                                Level.WARNING,
                                "Honcho dialectic user modeling pass failed (non-critical)",
                                e);
                    }
                });
    }

    Model resolveDialecticModel(
            AgentInfo agent, ProviderInfo fallbackProvider, String fallbackModelId) {
        if (modelRoutingService != null) {
            ResolvedModelSpec aux = modelRoutingService.resolveAuxiliaryModel(agent).orElse(null);
            if (aux != null && aux.provider() != null && !aux.modelId().isBlank()) {
                LOGGER.log(
                        Level.FINE,
                        "Routing DialecticUserModeling LLM call for agent={0} to Executor"
                                + " model={1}/{2}",
                        new Object[] {
                            agent != null ? agent.getId() : "null", aux.providerId(), aux.modelId()
                        });
                return buildChatModel(aux.provider(), aux.modelId());
            }
        }
        if (fallbackProvider == null || fallbackModelId == null || fallbackModelId.isBlank()) {
            return null;
        }
        return buildChatModel(fallbackProvider, fallbackModelId);
    }

    /**
     * Loads the current prompt-cache friendly User Peer and Agent Peer snapshot for system prompt
     * injection.
     *
     * @param agentId agent identifier
     * @return current {@link PeerSnapshot} (empty fields if none synthesized yet)
     */
    public PeerSnapshot getSnapshot(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return new PeerSnapshot("", "", "", 0, 0L);
        }
        try {
            return databaseManager.executeQuery(
                    conn -> {
                        try (PreparedStatement ps =
                                conn.prepareStatement(
                                        """
                                        SELECT user_peer_markdown, agent_peer_markdown, version, updated_at
                                        FROM dialectic_peer_snapshots
                                        WHERE agent_id = ?
                                        """)) {
                            ps.setString(1, agentId);
                            try (ResultSet rs = ps.executeQuery()) {
                                if (rs.next()) {
                                    return new PeerSnapshot(
                                            agentId,
                                            rs.getString("user_peer_markdown"),
                                            rs.getString("agent_peer_markdown"),
                                            rs.getInt("version"),
                                            rs.getLong("updated_at"));
                                }
                            }
                        }
                        return new PeerSnapshot(agentId, "", "", 0, 0L);
                    });
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to read dialectic peer snapshot", e);
            return new PeerSnapshot(agentId, "", "", 0, 0L);
        }
    }

    /**
     * Lists existing dialectic claims for an agent ordered by confidence and evidence count
     * descending.
     *
     * @param agentId agent identifier
     * @param limit maximum number of claims to return
     * @return list of {@link DialecticClaim}
     */
    public List<DialecticClaim> listClaims(String agentId, int limit) {
        if (agentId == null || agentId.isBlank()) {
            return List.of();
        }
        try {
            return databaseManager.executeQuery(
                    conn -> {
                        List<DialecticClaim> claims = new ArrayList<>();
                        try (PreparedStatement ps =
                                conn.prepareStatement(
                                        """
                                        SELECT id, agent_id, peer_type, dimension, thesis_statement,
                                               context_condition, confidence, evidence_count,
                                               contradiction_count, updated_at
                                        FROM dialectic_claims
                                        WHERE agent_id = ? AND state = 'ACTIVE'
                                        ORDER BY confidence DESC, evidence_count DESC
                                        LIMIT ?
                                        """)) {
                            ps.setString(1, agentId);
                            ps.setInt(2, limit);
                            try (ResultSet rs = ps.executeQuery()) {
                                while (rs.next()) {
                                    claims.add(
                                            new DialecticClaim(
                                                    rs.getString("id"),
                                                    rs.getString("agent_id"),
                                                    rs.getString("peer_type"),
                                                    rs.getString("dimension"),
                                                    rs.getString("thesis_statement"),
                                                    rs.getString("context_condition"),
                                                    rs.getDouble("confidence"),
                                                    rs.getInt("evidence_count"),
                                                    rs.getInt("contradiction_count"),
                                                    rs.getLong("updated_at")));
                                }
                            }
                        }
                        return claims;
                    });
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to list dialectic claims", e);
            return List.of();
        }
    }

    /**
     * Answers a deep behavioral or situational question about the User Peer using accumulated
     * dialectic claims and the optionally configured LLM reasoner.
     *
     * @param agentId agent identifier
     * @param question specific question about the user's preferences or expectations
     * @param provider optional model provider for active reasoning synthesis
     * @param modelId optional model ID for active reasoning synthesis
     * @return dialectic answer resolving user expectations
     */
    public String queryUserPeerModel(
            String agentId, String question, ProviderInfo provider, String modelId) {
        LOGGER.log(
                Level.INFO,
                "Querying Honcho Dialectic User Model: agent={0}, question={1}",
                new Object[] {agentId, question});
        List<DialecticClaim> claims = listClaims(agentId, 30);
        PeerSnapshot snapshot = getSnapshot(agentId);
        if (claims.isEmpty() && snapshot.userPeerMarkdown().isBlank()) {
            return "No dialectic user profile claims have been accumulated yet for this user.";
        }
        StringBuilder context = new StringBuilder();
        context.append("## Current User Peer Snapshot\n")
                .append(snapshot.userPeerMarkdown())
                .append("\n\n## Agent Peer Collaboration Contract\n")
                .append(snapshot.agentPeerMarkdown())
                .append("\n\n## Granular Dialectic Claims (Thesis + Context + Confidence)\n");
        for (DialecticClaim c : claims) {
            context.append("- [")
                    .append(c.peerType())
                    .append("/")
                    .append(c.dimension())
                    .append(" | context=")
                    .append(c.contextCondition())
                    .append(" | conf=")
                    .append(String.format("%.2f", c.confidence()))
                    .append(" | evidence=")
                    .append(c.evidenceCount())
                    .append("] ")
                    .append(c.thesisStatement())
                    .append("\n");
        }
        if (provider == null || modelId == null || modelId.isBlank()) {
            return context.toString();
        }
        try {
            Model model = buildChatModel(provider, modelId);
            ReActAgent reasoner =
                    ReActAgent.builder()
                            .name("honcho-dialectic-query")
                            .model(model)
                            .maxIters(1)
                            .sysPrompt(
                                    "You are the Honcho Dialectic User Modeling Reasoner. Based on"
                                            + " the accumulated Thesis/Synthesis claims and context"
                                            + " conditions below, answer the agent's question about"
                                            + " how the user prefers tasks to be handled, resolving"
                                            + " any situational nuances concisely.\n\n"
                                            + context)
                            .build();
            Msg reply =
                    reasoner.call(Msg.builder().role(MsgRole.USER).textContent(question).build())
                            .block();
            return reply != null && reply.getTextContent() != null
                    ? reply.getTextContent()
                    : context.toString();
        } catch (Exception e) {
            LOGGER.log(
                    Level.WARNING,
                    "Fallback to raw dialectic claims due to model invocation error",
                    e);
            return context.toString();
        }
    }

    /**
     * Builds an {@link OpenAIChatModel} from Emailclaw's {@link ProviderInfo} and {@code modelId}.
     *
     * @param provider provider configuration
     * @param modelId target model identifier
     * @return configured {@link OpenAIChatModel}
     */
    public static OpenAIChatModel buildChatModel(ProviderInfo provider, String modelId) {
        ModelInfo selectedModel =
                provider.allModels().stream()
                        .filter(item -> modelId.equals(item.getId()))
                        .findFirst()
                        .orElse(null);
        Map<String, String> headers = ProviderRequestOptions.headersFor(provider);
        Map<String, Object> bodyParams =
                ProviderRequestOptions.bodyParamsFor(provider, selectedModel);
        GenerateOptions.Builder optBuilder = GenerateOptions.builder();
        if (!headers.isEmpty()) {
            optBuilder.additionalHeaders(headers);
        }
        if (!bodyParams.isEmpty()) {
            optBuilder.additionalBodyParams(bodyParams);
        }
        return OpenAIChatModel.builder()
                .apiKey(ProviderRequestOptions.apiKeyFor(provider))
                .baseUrl(provider.getBaseUrl())
                .modelName(modelId)
                .stream(false)
                .generateOptions(optBuilder.build())
                .nativeStructuredOutputWithTools(provider.isNativeStructuredOutputWithTools())
                .build();
    }

    private void runDialecticSynthesis(
            String agentId,
            String sessionId,
            String userMessage,
            String assistantMessage,
            Model model) {
        LOGGER.log(
                Level.INFO,
                "Starting Honcho post-turn dialectic synthesis: agent={0}, session={1}",
                new Object[] {agentId, sessionId});
        List<DialecticClaim> existingClaims = listClaims(agentId, 25);
        StringBuilder thesisBlock = new StringBuilder();
        if (existingClaims.isEmpty()) {
            thesisBlock.append("(No existing claims yet — initial observation phase)");
        } else {
            for (DialecticClaim c : existingClaims) {
                thesisBlock
                        .append("- id=")
                        .append(c.id())
                        .append(" | peer=")
                        .append(c.peerType())
                        .append(" | dim=")
                        .append(c.dimension())
                        .append(" | ctx=")
                        .append(c.contextCondition())
                        .append(" | conf=")
                        .append(String.format("%.2f", c.confidence()))
                        .append(" | statement=")
                        .append(c.thesisStatement())
                        .append("\n");
            }
        }

        String systemPrompt =
                """
                You are the Honcho Dialectic User Modeling Engine.
                Your task is to analyze the latest User-Assistant turn against existing Thesis claims
                and perform Hegelian Dialectic Reasoning (Thesis + Antithesis -> Synthesis).

                Rules:
                1. If the turn contains NO meaningful signal about user preferences, communication style,
                   domain expertise, workflow habits, or collaboration norms, return {"hasSignal": false}.
                2. If the user's behavior or feedback reinforces an existing claim, increment its confidence.
                3. If the user's behavior contradicts an existing claim (Antithesis), DO NOT blindly overwrite!
                   Instead, synthesize a context-conditioned claim (Synthesis) explaining WHEN each preference applies.
                4. Prune obsolete or redundant details ruthlessly to obey hard character ceilings:
                   userPeerMarkdown MUST be concise bullets strictly <= 1500 characters;
                   agentPeerMarkdown MUST be concise bullets strictly <= 900 characters.
                5. Return ONLY valid JSON matching this schema:
                {
                  "hasSignal": true,
                  "observedAntithesis": "Brief description of new behavioral signal or correction",
                  "reasoningTrace": "How Thesis and Antithesis were synthesized",
                  "upsertedClaims": [
                    {
                      "existingId": "optional existing claim id or null",
                      "peerType": "USER or AGENT",
                      "dimension": "COMMUNICATION_STYLE | DOMAIN_EXPERTISE | WORKFLOW_HABITS | IMPLICIT_GOALS | DECISION_HEURISTICS",
                      "thesisStatement": "Synthesized claim statement",
                      "contextCondition": "When this applies (e.g., 'general', 'email_drafting', 'debugging')",
                      "confidence": 0.85
                    }
                  ],
                  "userPeerMarkdown": "Compact markdown bullet summary (strictly <= 1500 characters) of User Peer traits",
                  "agentPeerMarkdown": "Compact markdown bullet summary (strictly <= 900 characters) of Agent Peer collaboration contract"
                }
                """;

        String userPrompt =
                "## Existing Thesis Claims\n"
                        + thesisBlock
                        + "\n\n## Latest Turn Observation\n[USER]:\n"
                        + userMessage
                        + "\n\n[ASSISTANT]:\n"
                        + (assistantMessage != null ? assistantMessage : "");

        ReActAgent synthesizer =
                ReActAgent.builder()
                        .name("honcho-dialectic-synthesizer")
                        .model(model)
                        .maxIters(1)
                        .sysPrompt(systemPrompt)
                        .build();

        Msg response =
                synthesizer
                        .call(Msg.builder().role(MsgRole.USER).textContent(userPrompt).build())
                        .block();
        if (response == null || response.getTextContent() == null) {
            return;
        }
        String jsonText = extractJsonObject(response.getTextContent());
        if (jsonText == null) {
            return;
        }
        applySynthesisResult(agentId, sessionId, jsonText);
    }

    void applySynthesisResult(String agentId, String sessionId, String jsonText) {
        try {
            JsonNode root = MAPPER.readTree(jsonText);
            if (!root.path("hasSignal").asBoolean(false)) {
                LOGGER.log(
                        Level.FINE,
                        "Honcho dialectic pass found no new behavioral signals: session={0}",
                        sessionId);
                return;
            }
            String observedAntithesis = root.path("observedAntithesis").asText("");
            String reasoningTrace = root.path("reasoningTrace").asText("");
            JsonNode claimsNode = root.path("upsertedClaims");
            String userMd =
                    enforceMarkdownBudget(
                            root.path("userPeerMarkdown").asText(""), USER_PEER_CHAR_BUDGET);
            String agentMd =
                    enforceMarkdownBudget(
                            root.path("agentPeerMarkdown").asText(""), AGENT_PEER_CHAR_BUDGET);

            if (shouldStageReview(agentId)) {
                PeerSnapshot current = getSnapshot(agentId);
                String effectiveUser = userMd.isBlank() ? current.userPeerMarkdown() : userMd;
                String effectiveAgent = agentMd.isBlank() ? current.agentPeerMarkdown() : agentMd;
                String beforeCombined =
                        formatCombinedPeerSnapshot(
                                current.userPeerMarkdown(), current.agentPeerMarkdown());
                String afterCombined = formatCombinedPeerSnapshot(effectiveUser, effectiveAgent);
                boolean hasClaims = claimsNode.isArray() && !claimsNode.isEmpty();
                if (!beforeCombined.equals(afterCombined) || hasClaims) {
                    String summary =
                            !observedAntithesis.isBlank()
                                    ? observedAntithesis
                                    : "Update Layer 3 User/Agent Peer Model";
                    proposalQueue.stageProposal(
                            agentId,
                            "",
                            sessionId != null ? sessionId : "",
                            MemoryChangeTier.USER_MODEL,
                            MemoryChangeSource.DIALECTIC_SYNTHESIS,
                            MemoryChangeAction.DIALECTIC_UPDATE,
                            "USER.md / PROFILE.md",
                            summary,
                            reasoningTrace,
                            beforeCombined,
                            afterCombined,
                            jsonText);
                }
                return;
            }
            applySynthesisResultDirect(agentId, sessionId, jsonText, null, null);
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to parse/apply Honcho dialectic synthesis JSON", e);
        }
    }

    /**
     * Commits a Honcho dialectic synthesis payload directly without entering review staging,
     * optionally overriding the synthesized {@code USER.md} and {@code PROFILE.md} snapshots with
     * user-edited text.
     */
    void applySynthesisResultDirect(
            String agentId,
            String sessionId,
            String jsonText,
            String editedUserMdOverride,
            String editedAgentMdOverride) {
        try {
            JsonNode root = MAPPER.readTree(jsonText);
            if (!root.path("hasSignal").asBoolean(false)) {
                return;
            }
            long now = DateTimeUtils.currentTimeMillis();
            String observedAntithesis = root.path("observedAntithesis").asText("");
            String reasoningTrace = root.path("reasoningTrace").asText("");
            JsonNode claimsNode = root.path("upsertedClaims");
            String rawUserMd =
                    editedUserMdOverride != null
                            ? editedUserMdOverride
                            : root.path("userPeerMarkdown").asText("");
            String rawAgentMd =
                    editedAgentMdOverride != null
                            ? editedAgentMdOverride
                            : root.path("agentPeerMarkdown").asText("");
            String userMd = enforceMarkdownBudget(rawUserMd, USER_PEER_CHAR_BUDGET);
            String agentMd = enforceMarkdownBudget(rawAgentMd, AGENT_PEER_CHAR_BUDGET);

            databaseManager.executeTransaction(
                    conn -> {
                        if (claimsNode.isArray()) {
                            for (JsonNode c : claimsNode) {
                                String existingId =
                                        c.hasNonNull("existingId")
                                                        && !c.path("existingId").asText().isBlank()
                                                ? c.path("existingId").asText()
                                                : null;
                                String peerType = c.path("peerType").asText("USER");
                                String dimension = c.path("dimension").asText("WORKFLOW_HABITS");
                                String statement = c.path("thesisStatement").asText("");
                                String condition = c.path("contextCondition").asText("general");
                                double confidence =
                                        Math.max(
                                                0.1,
                                                Math.min(0.99, c.path("confidence").asDouble(0.7)));
                                if (statement.isBlank()) {
                                    continue;
                                }
                                upsertClaim(
                                        conn,
                                        existingId,
                                        agentId,
                                        sessionId,
                                        peerType,
                                        dimension,
                                        statement,
                                        condition,
                                        confidence,
                                        now);
                            }
                        }

                        if (!observedAntithesis.isBlank()) {
                            try (PreparedStatement ps =
                                    conn.prepareStatement(
                                            """
                                            INSERT INTO dialectic_syntheses
                                                (id, agent_id, session_id, prior_thesis, observed_antithesis, resolved_synthesis, reasoning_trace, created_at)
                                            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                                            """)) {
                                ps.setString(1, UuidUtils.randomUUIDv7().toString());
                                ps.setString(2, agentId);
                                ps.setString(3, sessionId != null ? sessionId : "");
                                ps.setString(4, "");
                                ps.setString(5, observedAntithesis);
                                ps.setString(6, claimsNode.toString());
                                ps.setString(7, reasoningTrace);
                                ps.setLong(8, now);
                                ps.executeUpdate();
                            }
                        }

                        if (!userMd.isBlank() || !agentMd.isBlank()) {
                            try (PreparedStatement ps =
                                    conn.prepareStatement(
                                            """
                                            INSERT INTO dialectic_peer_snapshots
                                                (agent_id, user_peer_markdown, agent_peer_markdown, version, updated_at)
                                            VALUES (?, ?, ?, 1, ?)
                                            ON CONFLICT(agent_id) DO UPDATE SET
                                                user_peer_markdown = CASE WHEN excluded.user_peer_markdown != '' THEN excluded.user_peer_markdown ELSE dialectic_peer_snapshots.user_peer_markdown END,
                                                agent_peer_markdown = CASE WHEN excluded.agent_peer_markdown != '' THEN excluded.agent_peer_markdown ELSE dialectic_peer_snapshots.agent_peer_markdown END,
                                                version = dialectic_peer_snapshots.version + 1,
                                                updated_at = excluded.updated_at
                                            """)) {
                                ps.setString(1, agentId);
                                ps.setString(2, userMd);
                                ps.setString(3, agentMd);
                                ps.setLong(4, now);
                                ps.executeUpdate();
                            }
                        }
                    });

            if (!userMd.isBlank() || !agentMd.isBlank()) {
                syncSnapshotToWorkspaceFiles(
                        agentId,
                        userMd.isBlank() ? null : userMd,
                        agentMd.isBlank() ? null : agentMd);
            }
            LOGGER.log(
                    Level.INFO,
                    "Updated Honcho Dialectic User Model for agent={0}, session={1}",
                    new Object[] {agentId, sessionId});
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to parse/apply Honcho dialectic synthesis JSON", e);
        }
    }

    /**
     * Records or reinforces an explicit user preference directly inside Layer 3 ({@code
     * dialectic_claims} and {@code USER.md}) so there is a Single Source of Truth for user
     * preferences across explicit tool calls and dialectic learning.
     *
     * @param agentId agent identifier
     * @param key concise snake_case preference key (stored as context condition)
     * @param content preference description
     * @param sessionId optional active session ID
     * @return {@link DialecticClaimMutationResult}
     */
    public DialecticClaimMutationResult recordExplicitUserPreference(
            String agentId, String key, String content, String sessionId) {
        if (agentId == null || agentId.isBlank() || key == null || key.isBlank()) {
            return new DialecticClaimMutationResult(
                    false,
                    "Error: agentId and preference key are required.",
                    0,
                    USER_PEER_CHAR_BUDGET);
        }
        if (content == null || content.isBlank()) {
            return new DialecticClaimMutationResult(
                    false,
                    "Error: preference content must not be empty.",
                    getSnapshot(agentId).userPeerMarkdown().length(),
                    USER_PEER_CHAR_BUDGET);
        }
        String cleanKey = key.trim();
        String statement = content.strip().replace("\r", " ").replace("\n", " ");
        if (shouldStageReview(agentId)) {
            PeerSnapshot current = getSnapshot(agentId);
            String beforeUserMd = current.userPeerMarkdown();
            boolean exists = hasActiveExplicitPreference(agentId, cleanKey);
            String projectedUserMd =
                    projectUserMarkdownWithExplicitPreference(agentId, cleanKey, statement);
            if (!beforeUserMd.equals(projectedUserMd)) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("op", "EXPLICIT_UPSERT");
                payload.put("key", cleanKey);
                payload.put("content", statement);
                payload.put("sessionId", sessionId != null ? sessionId : "");
                MemoryChangeProposal proposal =
                        proposalQueue.stageProposal(
                                agentId,
                                "",
                                sessionId != null ? sessionId : "",
                                MemoryChangeTier.USER_MODEL,
                                MemoryChangeSource.AGENT_TOOL,
                                exists ? MemoryChangeAction.REPLACE : MemoryChangeAction.ADD,
                                cleanKey,
                                (exists ? "Update" : "Add") + " user preference '" + cleanKey + "'",
                                "Agent proposed updating Layer 3 User Model (USER.md).",
                                beforeUserMd,
                                projectedUserMd,
                                toJsonPayload(payload));
                return new DialecticClaimMutationResult(
                        true,
                        "Queued user preference '"
                                + cleanKey
                                + "' for user review (proposalId="
                                + proposal.shortId()
                                + "). [USER.md Budget: "
                                + beforeUserMd.length()
                                + "/"
                                + USER_PEER_CHAR_BUDGET
                                + " chars].",
                        beforeUserMd.length(),
                        USER_PEER_CHAR_BUDGET);
            }
        }
        return recordExplicitUserPreferenceDirect(agentId, cleanKey, statement, sessionId);
    }

    /** Records an explicit user preference directly without entering review staging. */
    public DialecticClaimMutationResult recordExplicitUserPreferenceDirect(
            String agentId, String key, String content, String sessionId) {
        if (agentId == null || agentId.isBlank() || key == null || key.isBlank()) {
            return new DialecticClaimMutationResult(
                    false,
                    "Error: agentId and preference key are required.",
                    0,
                    USER_PEER_CHAR_BUDGET);
        }
        if (content == null || content.isBlank()) {
            return new DialecticClaimMutationResult(
                    false,
                    "Error: preference content must not be empty.",
                    getSnapshot(agentId).userPeerMarkdown().length(),
                    USER_PEER_CHAR_BUDGET);
        }
        String cleanKey = key.trim();
        String statement = content.strip().replace("\r", " ").replace("\n", " ");
        long now = DateTimeUtils.currentTimeMillis();
        AtomicReference<String> rebuiltHolder = new AtomicReference<>("");
        databaseManager.executeTransaction(
                conn -> {
                    String existingId = null;
                    try (PreparedStatement sel =
                            conn.prepareStatement(
                                    """
                                    SELECT id
                                    FROM dialectic_claims
                                    WHERE agent_id = ? AND peer_type = 'USER'
                                      AND dimension = 'EXPLICIT_PREFERENCE'
                                      AND LOWER(context_condition) = LOWER(?)
                                      AND state = 'ACTIVE'
                                    LIMIT 1
                                    """)) {
                        sel.setString(1, agentId);
                        sel.setString(2, cleanKey);
                        try (ResultSet rs = sel.executeQuery()) {
                            if (rs.next()) {
                                existingId = rs.getString("id");
                            }
                        }
                    }
                    if (existingId != null) {
                        upsertClaim(
                                conn,
                                existingId,
                                agentId,
                                sessionId,
                                "USER",
                                "EXPLICIT_PREFERENCE",
                                statement,
                                cleanKey,
                                0.95,
                                now);
                    } else {
                        upsertClaim(
                                conn,
                                null,
                                agentId,
                                sessionId,
                                "USER",
                                "EXPLICIT_PREFERENCE",
                                statement,
                                cleanKey,
                                0.95,
                                now);
                    }
                    String userMd =
                            renderActiveClaimsMarkdown(
                                    conn, agentId, "USER", USER_PEER_CHAR_BUDGET);
                    upsertExplicitPeerSnapshot(conn, agentId, userMd, null, now);
                    rebuiltHolder.set(userMd);
                });
        String rebuiltUserMd = rebuiltHolder.get();
        syncSnapshotToWorkspaceFiles(agentId, rebuiltUserMd, null);
        LOGGER.log(
                Level.INFO,
                "Recorded explicit user preference into Layer 3 User Model: agent={0}, key={1},"
                        + " userMd={2}/{3} chars",
                new Object[] {agentId, cleanKey, rebuiltUserMd.length(), USER_PEER_CHAR_BUDGET});
        return new DialecticClaimMutationResult(
                true,
                "Recorded user preference '"
                        + cleanKey
                        + "' in Layer 3 User Model. [USER.md Budget: "
                        + rebuiltUserMd.length()
                        + "/"
                        + USER_PEER_CHAR_BUDGET
                        + " chars].",
                rebuiltUserMd.length(),
                USER_PEER_CHAR_BUDGET);
    }

    /**
     * Archives matching active User Peer preference claims (by key or substring) and refreshes
     * {@code USER.md} and {@code dialectic_peer_snapshots}.
     *
     * @param agentId agent identifier
     * @param keyOrText preference key or unique identifying substring
     * @return {@link DialecticClaimMutationResult}
     */
    public DialecticClaimMutationResult removeExplicitUserPreference(
            String agentId, String keyOrText) {
        if (agentId == null || agentId.isBlank() || keyOrText == null || keyOrText.isBlank()) {
            return new DialecticClaimMutationResult(
                    false,
                    "Error: agentId and key/oldText are required.",
                    0,
                    USER_PEER_CHAR_BUDGET);
        }
        String needle = keyOrText.trim();
        if (shouldStageReview(agentId)) {
            List<String> matchingIds = findMatchingActiveUserClaimIds(agentId, needle);
            if (matchingIds.isEmpty()) {
                int currentChars = getSnapshot(agentId).userPeerMarkdown().length();
                return new DialecticClaimMutationResult(
                        false,
                        "No active user preference matching '" + needle + "' found in Layer 3.",
                        currentChars,
                        USER_PEER_CHAR_BUDGET);
            }
            String beforeUserMd = getSnapshot(agentId).userPeerMarkdown();
            String projectedUserMd = projectUserMarkdownWithoutClaimIds(agentId, matchingIds);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("op", "EXPLICIT_REMOVE");
            payload.put("keyOrText", needle);
            MemoryChangeProposal proposal =
                    proposalQueue.stageProposal(
                            agentId,
                            "",
                            "",
                            MemoryChangeTier.USER_MODEL,
                            MemoryChangeSource.AGENT_TOOL,
                            MemoryChangeAction.REMOVE,
                            needle,
                            "Remove user preference '" + needle + "'",
                            "Agent proposed archiving matching Layer 3 preference claim(s).",
                            beforeUserMd,
                            projectedUserMd,
                            toJsonPayload(payload));
            return new DialecticClaimMutationResult(
                    true,
                    "Queued user preference removal '"
                            + needle
                            + "' for user review (proposalId="
                            + proposal.shortId()
                            + "). [USER.md Budget: "
                            + beforeUserMd.length()
                            + "/"
                            + USER_PEER_CHAR_BUDGET
                            + " chars].",
                    beforeUserMd.length(),
                    USER_PEER_CHAR_BUDGET);
        }
        return removeExplicitUserPreferenceDirect(agentId, needle);
    }

    /** Archives matching active User Peer preference claims directly without review staging. */
    public DialecticClaimMutationResult removeExplicitUserPreferenceDirect(
            String agentId, String keyOrText) {
        if (agentId == null || agentId.isBlank() || keyOrText == null || keyOrText.isBlank()) {
            return new DialecticClaimMutationResult(
                    false,
                    "Error: agentId and key/oldText are required.",
                    0,
                    USER_PEER_CHAR_BUDGET);
        }
        String needle = keyOrText.trim();
        long now = DateTimeUtils.currentTimeMillis();
        AtomicReference<String> updatedHolder = new AtomicReference<>();
        databaseManager.executeTransaction(
                conn -> {
                    int archived;
                    try (PreparedStatement ps =
                            conn.prepareStatement(
                                    """
                                    UPDATE dialectic_claims
                                    SET state = 'ARCHIVED', updated_at = ?
                                    WHERE agent_id = ? AND peer_type = 'USER'
                                      AND state = 'ACTIVE'
                                      AND LOWER(context_condition) = LOWER(?)
                                    """)) {
                        ps.setLong(1, now);
                        ps.setString(2, agentId);
                        ps.setString(3, needle);
                        archived = ps.executeUpdate();
                    }
                    if (archived == 0 && needle.length() >= 3) {
                        try (PreparedStatement ps =
                                conn.prepareStatement(
                                        """
                                        UPDATE dialectic_claims
                                        SET state = 'ARCHIVED', updated_at = ?
                                        WHERE agent_id = ? AND peer_type = 'USER'
                                          AND state = 'ACTIVE'
                                          AND LOWER(thesis_statement) LIKE ?
                                        """)) {
                            ps.setLong(1, now);
                            ps.setString(2, agentId);
                            ps.setString(3, "%" + needle.toLowerCase(Locale.ROOT) + "%");
                            archived = ps.executeUpdate();
                        }
                    }
                    if (archived == 0) {
                        return;
                    }
                    String userMd =
                            renderActiveClaimsMarkdown(
                                    conn, agentId, "USER", USER_PEER_CHAR_BUDGET);
                    upsertExplicitPeerSnapshot(conn, agentId, userMd, null, now);
                    updatedHolder.set(userMd);
                });
        String updatedUserMd = updatedHolder.get();
        if (updatedUserMd == null) {
            int currentChars = getSnapshot(agentId).userPeerMarkdown().length();
            return new DialecticClaimMutationResult(
                    false,
                    "No active user preference matching '" + needle + "' found in Layer 3.",
                    currentChars,
                    USER_PEER_CHAR_BUDGET);
        }
        syncSnapshotToWorkspaceFiles(agentId, updatedUserMd, null);
        LOGGER.log(
                Level.INFO,
                "Removed user preference from Layer 3 User Model: agent={0}, key={1},"
                        + " userMd={2}/{3} chars",
                new Object[] {agentId, needle, updatedUserMd.length(), USER_PEER_CHAR_BUDGET});
        return new DialecticClaimMutationResult(
                true,
                "Removed matching user preference(s) for '"
                        + needle
                        + "'. [USER.md Budget: "
                        + updatedUserMd.length()
                        + "/"
                        + USER_PEER_CHAR_BUDGET
                        + " chars].",
                updatedUserMd.length(),
                USER_PEER_CHAR_BUDGET);
    }

    /**
     * Decays unreinforced dialectic claims, archives claims whose confidence drops below threshold
     * or that overflow {@link #MAX_ACTIVE_CLAIMS_PER_AGENT}, and refreshes bounded {@code USER.md}
     * and {@code PROFILE.md} snapshots when changes occur.
     *
     * @param agentId agent identifier
     * @param nowEpochMs reference timestamp in epoch millis
     * @param decayAfterDays inactivity window before confidence decay begins
     * @param decayFactor multiplicative confidence decay factor per sweep
     * @param archiveConfidenceThreshold minimum confidence required to stay {@code ACTIVE}
     * @return {@link ClaimCurationStats}
     */
    public ClaimCurationStats curateClaims(
            String agentId,
            long nowEpochMs,
            int decayAfterDays,
            double decayFactor,
            double archiveConfidenceThreshold) {
        if (agentId == null || agentId.isBlank()) {
            return new ClaimCurationStats(0, 0, 0);
        }
        record ActiveClaimRow(
                String id,
                String peerType,
                String dimension,
                double confidence,
                int evidenceCount,
                long lastReinforcedAt) {}
        long decayCutoff = nowEpochMs - (long) decayAfterDays * MILLIS_PER_DAY;
        long explicitCutoff = nowEpochMs - (long) decayAfterDays * 3L * MILLIS_PER_DAY;

        List<String> snapshotUpdates = new ArrayList<>(2);
        AtomicReference<ClaimCurationStats> statsHolder =
                new AtomicReference<>(new ClaimCurationStats(0, 0, 0));
        if (shouldStageReview(agentId)) {
            stageCurateClaimsIfNeeded(
                    agentId, nowEpochMs, decayAfterDays, decayFactor, archiveConfidenceThreshold);
            int activeCount = listClaims(agentId, MAX_ACTIVE_CLAIMS_PER_AGENT * 2).size();
            return new ClaimCurationStats(0, 0, activeCount);
        }
        databaseManager.executeTransaction(
                conn -> {
                    List<ActiveClaimRow> active = new ArrayList<>();
                    try (PreparedStatement sel =
                            conn.prepareStatement(
                                    """
                                    SELECT id, peer_type, dimension, confidence,
                                           evidence_count,
                                           CASE WHEN last_reinforced_at > 0 THEN last_reinforced_at ELSE updated_at END AS ref_ts
                                    FROM dialectic_claims
                                    WHERE agent_id = ? AND state = 'ACTIVE'
                                    """)) {
                        sel.setString(1, agentId);
                        try (ResultSet rs = sel.executeQuery()) {
                            while (rs.next()) {
                                active.add(
                                        new ActiveClaimRow(
                                                rs.getString("id"),
                                                rs.getString("peer_type"),
                                                rs.getString("dimension"),
                                                rs.getDouble("confidence"),
                                                rs.getInt("evidence_count"),
                                                rs.getLong("ref_ts")));
                            }
                        }
                    }
                    if (active.isEmpty()) {
                        return;
                    }

                    Map<String, Double> decayedMap = new LinkedHashMap<>();
                    List<String> archiveIds = new ArrayList<>();
                    List<ActiveClaimRow> surviving = new ArrayList<>();
                    boolean touchedUser = false;
                    boolean touchedAgent = false;

                    for (ActiveClaimRow row : active) {
                        boolean isExplicit =
                                "EXPLICIT_PREFERENCE".equalsIgnoreCase(row.dimension());
                        boolean stale =
                                isExplicit
                                        ? (row.evidenceCount() <= 1
                                                && row.lastReinforcedAt() < explicitCutoff)
                                        : (row.lastReinforcedAt() < decayCutoff);
                        if (stale) {
                            double newConf = row.confidence() * decayFactor;
                            if (newConf < archiveConfidenceThreshold) {
                                archiveIds.add(row.id());
                                if ("AGENT".equalsIgnoreCase(row.peerType())) {
                                    touchedAgent = true;
                                } else {
                                    touchedUser = true;
                                }
                            } else {
                                decayedMap.put(row.id(), newConf);
                                surviving.add(
                                        new ActiveClaimRow(
                                                row.id(),
                                                row.peerType(),
                                                row.dimension(),
                                                newConf,
                                                row.evidenceCount(),
                                                row.lastReinforcedAt()));
                                if ("AGENT".equalsIgnoreCase(row.peerType())) {
                                    touchedAgent = true;
                                } else {
                                    touchedUser = true;
                                }
                            }
                        } else {
                            surviving.add(row);
                        }
                    }

                    if (surviving.size() > MAX_ACTIVE_CLAIMS_PER_AGENT) {
                        surviving.sort(
                                Comparator.comparingDouble(ActiveClaimRow::confidence)
                                        .thenComparingInt(ActiveClaimRow::evidenceCount)
                                        .thenComparingLong(ActiveClaimRow::lastReinforcedAt));
                        int excess = surviving.size() - MAX_ACTIVE_CLAIMS_PER_AGENT;
                        for (int i = 0; i < excess; i++) {
                            ActiveClaimRow drop = surviving.get(i);
                            decayedMap.remove(drop.id());
                            archiveIds.add(drop.id());
                            if ("AGENT".equalsIgnoreCase(drop.peerType())) {
                                touchedAgent = true;
                            } else {
                                touchedUser = true;
                            }
                        }
                    }

                    if (!decayedMap.isEmpty()) {
                        try (PreparedStatement upd =
                                conn.prepareStatement(
                                        "UPDATE dialectic_claims SET confidence = ? WHERE"
                                                + " id = ? AND agent_id = ?")) {
                            for (Map.Entry<String, Double> e : decayedMap.entrySet()) {
                                upd.setDouble(1, e.getValue());
                                upd.setString(2, e.getKey());
                                upd.setString(3, agentId);
                                upd.addBatch();
                            }
                            upd.executeBatch();
                        }
                    }

                    if (!archiveIds.isEmpty()) {
                        try (PreparedStatement upd =
                                conn.prepareStatement(
                                        "UPDATE dialectic_claims SET state = 'ARCHIVED',"
                                                + " updated_at = ? WHERE id = ? AND"
                                                + " agent_id = ?")) {
                            for (String id : archiveIds) {
                                upd.setLong(1, nowEpochMs);
                                upd.setString(2, id);
                                upd.setString(3, agentId);
                                upd.addBatch();
                            }
                            upd.executeBatch();
                        }
                    }

                    int remaining = active.size() - archiveIds.size();
                    if (!decayedMap.isEmpty() || !archiveIds.isEmpty()) {
                        String newUserMd =
                                touchedUser
                                        ? renderActiveClaimsMarkdown(
                                                conn, agentId, "USER", USER_PEER_CHAR_BUDGET)
                                        : null;
                        String newAgentMd =
                                touchedAgent
                                        ? renderActiveClaimsMarkdown(
                                                conn, agentId, "AGENT", AGENT_PEER_CHAR_BUDGET)
                                        : null;
                        if (newUserMd != null || newAgentMd != null) {
                            upsertExplicitPeerSnapshot(
                                    conn, agentId, newUserMd, newAgentMd, nowEpochMs);
                            snapshotUpdates.add(newUserMd);
                            snapshotUpdates.add(newAgentMd);
                        }
                    }
                    statsHolder.set(
                            new ClaimCurationStats(
                                    decayedMap.size(), archiveIds.size(), remaining));
                });
        ClaimCurationStats stats = statsHolder.get();
        if (snapshotUpdates.size() == 2) {
            syncSnapshotToWorkspaceFiles(agentId, snapshotUpdates.get(0), snapshotUpdates.get(1));
        }
        if (stats.decayedCount() > 0 || stats.archivedCount() > 0) {
            LOGGER.log(
                    Level.INFO,
                    "Curated dialectic claims for agent={0}: decayed={1}, archived={2},"
                            + " activeRemaining={3}",
                    new Object[] {
                        agentId,
                        stats.decayedCount(),
                        stats.archivedCount(),
                        stats.activeRemaining()
                    });
        }
        return stats;
    }

    private static String renderActiveClaimsMarkdown(
            Connection conn, String agentId, String peerType, int maxChars) throws SQLException {
        List<String> lines = new ArrayList<>();
        try (PreparedStatement ps =
                conn.prepareStatement(
                        """
                        SELECT thesis_statement, context_condition
                        FROM dialectic_claims
                        WHERE agent_id = ? AND peer_type = ? AND state = 'ACTIVE'
                        ORDER BY confidence DESC, evidence_count DESC, updated_at DESC
                        """)) {
            ps.setString(1, agentId);
            ps.setString(2, peerType);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String cond = rs.getString("context_condition");
                    String stmt = rs.getString("thesis_statement");
                    String bullet =
                            (cond != null && !cond.isBlank() && !"general".equalsIgnoreCase(cond))
                                    ? "- [" + cond.strip() + "] " + stmt.strip()
                                    : "- " + stmt.strip();
                    lines.add(bullet);
                }
            }
        }
        return enforceMarkdownBudget(String.join("\n", lines), maxChars);
    }

    private static void upsertExplicitPeerSnapshot(
            Connection conn, String agentId, String userMd, String agentMd, long now)
            throws SQLException {
        String existingUser = "";
        String existingAgent = "";
        try (PreparedStatement sel =
                conn.prepareStatement(
                        """
                        SELECT user_peer_markdown, agent_peer_markdown
                        FROM dialectic_peer_snapshots
                        WHERE agent_id = ?
                        """)) {
            sel.setString(1, agentId);
            try (ResultSet rs = sel.executeQuery()) {
                if (rs.next()) {
                    existingUser = rs.getString("user_peer_markdown");
                    existingAgent = rs.getString("agent_peer_markdown");
                }
            }
        }
        String finalUser = userMd != null ? userMd : existingUser;
        String finalAgent = agentMd != null ? agentMd : existingAgent;
        try (PreparedStatement ps =
                conn.prepareStatement(
                        """
                        INSERT INTO dialectic_peer_snapshots
                            (agent_id, user_peer_markdown, agent_peer_markdown, version, updated_at)
                        VALUES (?, ?, ?, 1, ?)
                        ON CONFLICT(agent_id) DO UPDATE SET
                            user_peer_markdown = excluded.user_peer_markdown,
                            agent_peer_markdown = excluded.agent_peer_markdown,
                            version = dialectic_peer_snapshots.version + 1,
                            updated_at = excluded.updated_at
                        """)) {
            ps.setString(1, agentId);
            ps.setString(2, finalUser != null ? finalUser : "");
            ps.setString(3, finalAgent != null ? finalAgent : "");
            ps.setLong(4, now);
            ps.executeUpdate();
        }
    }

    private void upsertClaim(
            Connection conn,
            String existingId,
            String agentId,
            String sessionId,
            String peerType,
            String dimension,
            String statement,
            String condition,
            double confidence,
            long now)
            throws SQLException {
        if (existingId != null) {
            try (PreparedStatement ps =
                    conn.prepareStatement(
                            """
                            UPDATE dialectic_claims
                            SET thesis_statement = ?,
                                context_condition = ?,
                                confidence = ?,
                                evidence_count = evidence_count + 1,
                                contradiction_count = CASE WHEN context_condition != ? THEN contradiction_count + 1 ELSE contradiction_count END,
                                source_session_id = ?,
                                state = 'ACTIVE',
                                last_reinforced_at = ?,
                                updated_at = ?
                            WHERE id = ? AND agent_id = ?
                            """)) {
                ps.setString(1, statement);
                ps.setString(2, condition);
                ps.setDouble(3, confidence);
                ps.setString(4, condition);
                ps.setString(5, sessionId);
                ps.setLong(6, now);
                ps.setLong(7, now);
                ps.setString(8, existingId);
                ps.setString(9, agentId);
                if (ps.executeUpdate() > 0) {
                    return;
                }
            }
        }
        try (PreparedStatement ps =
                conn.prepareStatement(
                        """
                        INSERT INTO dialectic_claims
                            (id, agent_id, peer_type, dimension, thesis_statement, context_condition,
                             confidence, evidence_count, contradiction_count, supporting_quotes, source_session_id, state, last_reinforced_at, created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, 1, 0, '[]', ?, 'ACTIVE', ?, ?, ?)
                        """)) {
            ps.setString(1, UuidUtils.randomUUIDv7().toString());
            ps.setString(2, agentId);
            ps.setString(3, peerType);
            ps.setString(4, dimension);
            ps.setString(5, statement);
            ps.setString(6, condition);
            ps.setDouble(7, confidence);
            ps.setString(8, sessionId);
            ps.setLong(9, now);
            ps.setLong(10, now);
            ps.setLong(11, now);
            ps.executeUpdate();
        }
    }

    private void syncSnapshotToWorkspaceFiles(String agentId, String userMd, String agentMd) {
        try {
            Path workspace = appContext.workspaceFor(agentId);
            Files.createDirectories(workspace);
            if (userMd != null) {
                Path userFile = workspace.resolve("USER.md");
                String content =
                        "# USER PEER DIALECTIC PROFILE (Honcho Synthesis)\n\n"
                                + (userMd.isBlank()
                                        ? "(No active user preferences recorded yet)"
                                        : userMd.strip())
                                + "\n";
                Files.writeString(userFile, content, StandardCharsets.UTF_8);
            }
            if (agentMd != null) {
                Path profileFile = workspace.resolve(WorkspacePaths.PROFILE_MD);
                String content =
                        agentMd.isBlank()
                                ? "# PROFILE\n\nIdentity and user profile.\n"
                                : "# AGENT PEER COLLABORATION CONTRACT (Honcho Synthesis)\n\n"
                                        + agentMd.strip()
                                        + "\n";
                Files.writeString(profileFile, content, StandardCharsets.UTF_8);
            }
            LOGGER.log(
                    Level.INFO,
                    "Synchronized Honcho USER.md and PROFILE.md in workspace for agent={0}",
                    agentId);
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Failed to sync USER.md / PROFILE.md to workspace", e);
        }
    }

    /**
     * Applies user-edited {@code USER.md} text directly after enforcing {@link
     * #USER_PEER_CHAR_BUDGET}.
     */
    DialecticClaimMutationResult applyApprovedUserMarkdownOverride(
            String agentId, String editedUserMd, String key, String sessionId) {
        String raw = editedUserMd == null ? "" : editedUserMd.strip();
        if (raw.length() > USER_PEER_CHAR_BUDGET) {
            return new DialecticClaimMutationResult(
                    false,
                    "REJECTED: Edited USER.md exceeds hard character budget ("
                            + raw.length()
                            + "/"
                            + USER_PEER_CHAR_BUDGET
                            + " chars).",
                    raw.length(),
                    USER_PEER_CHAR_BUDGET);
        }
        long now = DateTimeUtils.currentTimeMillis();
        databaseManager.executeTransaction(
                conn -> {
                    upsertExplicitPeerSnapshot(conn, agentId, raw, null, now);
                });
        syncSnapshotToWorkspaceFiles(agentId, raw, null);
        LOGGER.log(
                Level.INFO,
                "Applied user-edited USER.md snapshot for agent={0}, key={1}, chars={2}/{3}",
                new Object[] {agentId, key, raw.length(), USER_PEER_CHAR_BUDGET});
        return new DialecticClaimMutationResult(
                true,
                "Applied edited USER.md snapshot ("
                        + raw.length()
                        + "/"
                        + USER_PEER_CHAR_BUDGET
                        + " chars).",
                raw.length(),
                USER_PEER_CHAR_BUDGET);
    }

    /**
     * Commits an approved Layer 3 Curator decay/archive batch directly and optionally applies user
     * overrides to {@code USER.md} / {@code PROFILE.md}.
     */
    ClaimCurationStats applyApprovedClaimCurationDirect(
            String agentId,
            List<String> archiveIds,
            Map<String, Double> decayedMap,
            long nowEpochMs,
            String editedUserMdOverride,
            String editedAgentMdOverride) {
        List<String> snapshotUpdates = new ArrayList<>(2);
        databaseManager.executeTransaction(
                conn -> {
                    if (decayedMap != null && !decayedMap.isEmpty()) {
                        try (PreparedStatement upd =
                                conn.prepareStatement(
                                        "UPDATE dialectic_claims SET confidence = ? WHERE"
                                                + " id = ? AND agent_id = ?")) {
                            for (Map.Entry<String, Double> e : decayedMap.entrySet()) {
                                upd.setDouble(1, e.getValue());
                                upd.setString(2, e.getKey());
                                upd.setString(3, agentId);
                                upd.addBatch();
                            }
                            upd.executeBatch();
                        }
                    }
                    if (archiveIds != null && !archiveIds.isEmpty()) {
                        try (PreparedStatement upd =
                                conn.prepareStatement(
                                        "UPDATE dialectic_claims SET state = 'ARCHIVED',"
                                                + " updated_at = ? WHERE id = ? AND"
                                                + " agent_id = ?")) {
                            for (String id : archiveIds) {
                                upd.setLong(1, nowEpochMs);
                                upd.setString(2, id);
                                upd.setString(3, agentId);
                                upd.addBatch();
                            }
                            upd.executeBatch();
                        }
                    }
                    String newUserMd =
                            editedUserMdOverride != null
                                    ? enforceMarkdownBudget(
                                            editedUserMdOverride, USER_PEER_CHAR_BUDGET)
                                    : renderActiveClaimsMarkdown(
                                            conn, agentId, "USER", USER_PEER_CHAR_BUDGET);
                    String newAgentMd =
                            editedAgentMdOverride != null
                                    ? enforceMarkdownBudget(
                                            editedAgentMdOverride, AGENT_PEER_CHAR_BUDGET)
                                    : renderActiveClaimsMarkdown(
                                            conn, agentId, "AGENT", AGENT_PEER_CHAR_BUDGET);
                    upsertExplicitPeerSnapshot(conn, agentId, newUserMd, newAgentMd, nowEpochMs);
                    snapshotUpdates.add(newUserMd);
                    snapshotUpdates.add(newAgentMd);
                });
        if (snapshotUpdates.size() == 2) {
            syncSnapshotToWorkspaceFiles(agentId, snapshotUpdates.get(0), snapshotUpdates.get(1));
        }
        int remaining = listClaims(agentId, MAX_ACTIVE_CLAIMS_PER_AGENT * 2).size();
        return new ClaimCurationStats(
                decayedMap != null ? decayedMap.size() : 0,
                archiveIds != null ? archiveIds.size() : 0,
                remaining);
    }

    /** Formats combined {@code USER.md} and {@code PROFILE.md} snapshots for unified diff review. */
    public static String formatCombinedPeerSnapshot(String userMd, String agentMd) {
        String u = userMd == null ? "" : userMd.strip();
        String a = agentMd == null ? "" : agentMd.strip();
        return "## USER.md\n" + u + "\n\n## PROFILE.md\n" + a;
    }

    /** Splits a combined review snapshot back into {@code {userMd, agentMd}}. */
    public static String[] parseCombinedPeerSnapshot(String combined) {
        if (combined == null || combined.isBlank()) {
            return new String[] {"", ""};
        }
        int profileIdx = combined.indexOf("## PROFILE.md");
        int userIdx = combined.indexOf("## USER.md");
        if (userIdx >= 0 && profileIdx > userIdx) {
            String u = combined.substring(userIdx + "## USER.md".length(), profileIdx).strip();
            String a = combined.substring(profileIdx + "## PROFILE.md".length()).strip();
            return new String[] {u, a};
        }
        if (profileIdx >= 0) {
            return new String[] {
                "", combined.substring(profileIdx + "## PROFILE.md".length()).strip()
            };
        }
        if (userIdx >= 0) {
            return new String[] {combined.substring(userIdx + "## USER.md".length()).strip(), ""};
        }
        return new String[] {combined.strip(), ""};
    }

    private record ClaimProjectionRow(
            String id,
            String peerType,
            String dimension,
            String condition,
            String statement,
            double confidence,
            int evidenceCount,
            long lastReinforcedAt,
            long updatedAt) {}

    private void stageCurateClaimsIfNeeded(
            String agentId,
            long nowEpochMs,
            int decayAfterDays,
            double decayFactor,
            double archiveConfidenceThreshold) {
        long decayCutoff = nowEpochMs - (long) decayAfterDays * MILLIS_PER_DAY;
        long explicitCutoff = nowEpochMs - (long) decayAfterDays * 3L * MILLIS_PER_DAY;
        List<ClaimProjectionRow> active =
                databaseManager.executeQuery(
                        conn -> {
                            List<ClaimProjectionRow> rows = new ArrayList<>();
                            try (PreparedStatement sel =
                                    conn.prepareStatement(
                                            """
                                            SELECT id, peer_type, dimension, context_condition,
                                                   thesis_statement, confidence, evidence_count,
                                                   CASE WHEN last_reinforced_at > 0 THEN last_reinforced_at ELSE updated_at END AS ref_ts,
                                                   updated_at
                                            FROM dialectic_claims
                                            WHERE agent_id = ? AND state = 'ACTIVE'
                                            """)) {
                                sel.setString(1, agentId);
                                try (ResultSet rs = sel.executeQuery()) {
                                    while (rs.next()) {
                                        rows.add(
                                                new ClaimProjectionRow(
                                                        rs.getString("id"),
                                                        rs.getString("peer_type"),
                                                        rs.getString("dimension"),
                                                        rs.getString("context_condition"),
                                                        rs.getString("thesis_statement"),
                                                        rs.getDouble("confidence"),
                                                        rs.getInt("evidence_count"),
                                                        rs.getLong("ref_ts"),
                                                        rs.getLong("updated_at")));
                                    }
                                }
                            }
                            return rows;
                        });
        if (active.isEmpty()) {
            return;
        }
        Map<String, Double> decayedMap = new LinkedHashMap<>();
        List<String> archiveIds = new ArrayList<>();
        List<ClaimProjectionRow> surviving = new ArrayList<>();
        for (ClaimProjectionRow row : active) {
            boolean isExplicit = "EXPLICIT_PREFERENCE".equalsIgnoreCase(row.dimension());
            boolean stale =
                    isExplicit
                            ? (row.evidenceCount() <= 1 && row.lastReinforcedAt() < explicitCutoff)
                            : (row.lastReinforcedAt() < decayCutoff);
            if (stale) {
                double newConf = row.confidence() * decayFactor;
                if (newConf < archiveConfidenceThreshold) {
                    archiveIds.add(row.id());
                } else {
                    decayedMap.put(row.id(), newConf);
                    surviving.add(
                            new ClaimProjectionRow(
                                    row.id(),
                                    row.peerType(),
                                    row.dimension(),
                                    row.condition(),
                                    row.statement(),
                                    newConf,
                                    row.evidenceCount(),
                                    row.lastReinforcedAt(),
                                    row.updatedAt()));
                }
            } else {
                surviving.add(row);
            }
        }
        if (surviving.size() > MAX_ACTIVE_CLAIMS_PER_AGENT) {
            surviving.sort(
                    Comparator.comparingDouble(ClaimProjectionRow::confidence)
                            .thenComparingInt(ClaimProjectionRow::evidenceCount)
                            .thenComparingLong(ClaimProjectionRow::lastReinforcedAt));
            int excess = surviving.size() - MAX_ACTIVE_CLAIMS_PER_AGENT;
            for (int i = 0; i < excess; i++) {
                ClaimProjectionRow drop = surviving.get(i);
                decayedMap.remove(drop.id());
                archiveIds.add(drop.id());
            }
        }
        if (archiveIds.isEmpty()) {
            // Silent numeric confidence decay does not archive claims; apply directly.
            if (!decayedMap.isEmpty()) {
                applyApprovedClaimCurationDirect(
                        agentId, List.of(), decayedMap, nowEpochMs, null, null);
            }
            return;
        }
        PeerSnapshot current = getSnapshot(agentId);
        String beforeCombined =
                formatCombinedPeerSnapshot(current.userPeerMarkdown(), current.agentPeerMarkdown());
        String projectedUser =
                projectPeerMarkdownFromRows(surviving, archiveIds, "USER", USER_PEER_CHAR_BUDGET);
        String projectedAgent =
                projectPeerMarkdownFromRows(surviving, archiveIds, "AGENT", AGENT_PEER_CHAR_BUDGET);
        String afterCombined = formatCombinedPeerSnapshot(projectedUser, projectedAgent);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("op", "CURATOR_ARCHIVE");
        payload.put("archiveIds", archiveIds);
        payload.put("decayedMap", decayedMap);
        payload.put("nowEpochMs", nowEpochMs);
        proposalQueue.stageProposal(
                agentId,
                "",
                "",
                MemoryChangeTier.USER_MODEL,
                MemoryChangeSource.MEMORY_CURATOR,
                MemoryChangeAction.CURATOR_ARCHIVE,
                "USER.md / PROFILE.md",
                "Archive " + archiveIds.size() + " stale dialectic claim(s)",
                "MemoryCurator proposed archiving low-confidence or excess claims after"
                        + " inactivity decay.",
                beforeCombined,
                afterCombined,
                toJsonPayload(payload));
    }

    private boolean hasActiveExplicitPreference(String agentId, String cleanKey) {
        return databaseManager.executeQuery(
                conn -> {
                    try (PreparedStatement sel =
                            conn.prepareStatement(
                                    """
                                    SELECT 1 FROM dialectic_claims
                                    WHERE agent_id = ? AND peer_type = 'USER'
                                      AND dimension = 'EXPLICIT_PREFERENCE'
                                      AND LOWER(context_condition) = LOWER(?)
                                      AND state = 'ACTIVE'
                                    LIMIT 1
                                    """)) {
                        sel.setString(1, agentId);
                        sel.setString(2, cleanKey);
                        try (ResultSet rs = sel.executeQuery()) {
                            return rs.next();
                        }
                    }
                });
    }

    private String projectUserMarkdownWithExplicitPreference(
            String agentId, String cleanKey, String statement) {
        List<DialecticClaim> claims =
                new ArrayList<>(listClaims(agentId, MAX_ACTIVE_CLAIMS_PER_AGENT * 2));
        boolean replaced = false;
        for (int i = 0; i < claims.size(); i++) {
            DialecticClaim c = claims.get(i);
            if ("USER".equalsIgnoreCase(c.peerType())
                    && "EXPLICIT_PREFERENCE".equalsIgnoreCase(c.dimension())
                    && c.contextCondition().equalsIgnoreCase(cleanKey)) {
                claims.set(
                        i,
                        new DialecticClaim(
                                c.id(),
                                c.agentId(),
                                c.peerType(),
                                c.dimension(),
                                statement,
                                cleanKey,
                                0.95,
                                c.evidenceCount() + 1,
                                c.contradictionCount(),
                                DateTimeUtils.currentTimeMillis()));
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            claims.add(
                    new DialecticClaim(
                            "",
                            agentId,
                            "USER",
                            "EXPLICIT_PREFERENCE",
                            statement,
                            cleanKey,
                            0.95,
                            1,
                            0,
                            DateTimeUtils.currentTimeMillis()));
        }
        claims.sort(
                Comparator.comparingDouble(DialecticClaim::confidence)
                        .reversed()
                        .thenComparing(
                                Comparator.comparingInt(DialecticClaim::evidenceCount).reversed())
                        .thenComparing(
                                Comparator.comparingLong(DialecticClaim::updatedAt).reversed()));
        List<String> lines = new ArrayList<>();
        for (DialecticClaim c : claims) {
            if (!"USER".equalsIgnoreCase(c.peerType())) {
                continue;
            }
            lines.add(formatClaimBullet(c.contextCondition(), c.thesisStatement()));
        }
        return enforceMarkdownBudget(String.join("\n", lines), USER_PEER_CHAR_BUDGET);
    }

    private List<String> findMatchingActiveUserClaimIds(String agentId, String needle) {
        return databaseManager.executeQuery(
                conn -> {
                    List<String> ids = new ArrayList<>();
                    try (PreparedStatement ps =
                            conn.prepareStatement(
                                    """
                                    SELECT id FROM dialectic_claims
                                    WHERE agent_id = ? AND peer_type = 'USER'
                                      AND state = 'ACTIVE'
                                      AND LOWER(context_condition) = LOWER(?)
                                    """)) {
                        ps.setString(1, agentId);
                        ps.setString(2, needle);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                ids.add(rs.getString("id"));
                            }
                        }
                    }
                    if (ids.isEmpty() && needle.length() >= 3) {
                        try (PreparedStatement ps =
                                conn.prepareStatement(
                                        """
                                        SELECT id FROM dialectic_claims
                                        WHERE agent_id = ? AND peer_type = 'USER'
                                          AND state = 'ACTIVE'
                                          AND LOWER(thesis_statement) LIKE ?
                                        """)) {
                            ps.setString(1, agentId);
                            ps.setString(2, "%" + needle.toLowerCase(Locale.ROOT) + "%");
                            try (ResultSet rs = ps.executeQuery()) {
                                while (rs.next()) {
                                    ids.add(rs.getString("id"));
                                }
                            }
                        }
                    }
                    return ids;
                });
    }

    private String projectUserMarkdownWithoutClaimIds(String agentId, List<String> excludedIds) {
        List<String> lines = new ArrayList<>();
        for (DialecticClaim c : listClaims(agentId, MAX_ACTIVE_CLAIMS_PER_AGENT * 2)) {
            if ("USER".equalsIgnoreCase(c.peerType()) && !excludedIds.contains(c.id())) {
                lines.add(formatClaimBullet(c.contextCondition(), c.thesisStatement()));
            }
        }
        return enforceMarkdownBudget(String.join("\n", lines), USER_PEER_CHAR_BUDGET);
    }

    private static String projectPeerMarkdownFromRows(
            List<ClaimProjectionRow> survivingRows,
            List<String> archiveIds,
            String peerType,
            int maxChars) {
        List<Map.Entry<Double, String>> entries = new ArrayList<>();
        for (ClaimProjectionRow row : survivingRows) {
            if (archiveIds.contains(row.id()) || !peerType.equalsIgnoreCase(row.peerType())) {
                continue;
            }
            entries.add(
                    Map.entry(
                            row.confidence(), formatClaimBullet(row.condition(), row.statement())));
        }
        entries.sort(Map.Entry.<Double, String>comparingByKey(Comparator.reverseOrder()));
        return enforceMarkdownBudget(
                String.join("\n", entries.stream().map(Map.Entry::getValue).toList()), maxChars);
    }

    private static String formatClaimBullet(String cond, String stmt) {
        return (cond != null && !cond.isBlank() && !"general".equalsIgnoreCase(cond))
                ? "- [" + cond.strip() + "] " + stmt.strip()
                : "- " + stmt.strip();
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

    private static String extractJsonObject(String raw) {
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return raw.substring(start, end + 1);
        }
        return null;
    }

    @Override
    public void close() {
        executor.shutdownNow();
        LOGGER.info("DialecticUserModelingService shut down");
    }
}
