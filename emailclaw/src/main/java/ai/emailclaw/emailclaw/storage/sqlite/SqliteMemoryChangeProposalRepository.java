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
package ai.emailclaw.emailclaw.storage.sqlite;

import ai.emailclaw.emailclaw.service.memory.MemoryChangeAction;
import ai.emailclaw.emailclaw.service.memory.MemoryChangeProposal;
import ai.emailclaw.emailclaw.service.memory.MemoryChangeSource;
import ai.emailclaw.emailclaw.service.memory.MemoryChangeStatus;
import ai.emailclaw.emailclaw.service.memory.MemoryChangeTier;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.logging.Logger;

/**
 * SQLite repository persisting staged Hermes long-term memory change proposals.
 */
public class SqliteMemoryChangeProposalRepository {

    private static final Logger LOGGER =
            Logger.getLogger(SqliteMemoryChangeProposalRepository.class.getName());

    private static final String SELECT_COLUMNS =
            "id, agent_id, project_id, session_id, memory_tier, source, action, target_key,"
                    + " summary, rationale, before_content, after_content, payload_json, status,"
                    + " created_at, resolved_at";

    private final DatabaseManager databaseManager;

    /**
     * Constructs a proposal repository using Pure DI.
     *
     * @param databaseManager SQLite database manager
     */
    public SqliteMemoryChangeProposalRepository(DatabaseManager databaseManager) {
        this.databaseManager =
                Objects.requireNonNull(databaseManager, "databaseManager must not be null");
        LOGGER.info("SqliteMemoryChangeProposalRepository initialized");
    }

    /** Inserts a new staged proposal row. */
    public void insert(MemoryChangeProposal proposal) {
        Objects.requireNonNull(proposal, "proposal must not be null");
        databaseManager.executeTransaction(
                conn -> {
                    try (PreparedStatement ps =
                            conn.prepareStatement(
                                    """
                                    INSERT INTO memory_change_proposals
                                        (id, agent_id, project_id, session_id, memory_tier, source,
                                         action, target_key, summary, rationale, before_content,
                                         after_content, payload_json, status, created_at, resolved_at)
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                    """)) {
                        ps.setString(1, proposal.id());
                        ps.setString(2, proposal.agentId());
                        ps.setString(3, proposal.projectId());
                        ps.setString(4, proposal.sessionId());
                        ps.setString(5, proposal.memoryTier().name());
                        ps.setString(6, proposal.source().name());
                        ps.setString(7, proposal.action().name());
                        ps.setString(8, proposal.targetKey());
                        ps.setString(9, proposal.summary());
                        ps.setString(10, proposal.rationale());
                        ps.setString(11, proposal.beforeContent());
                        ps.setString(12, proposal.afterContent());
                        ps.setString(13, proposal.payloadJson());
                        ps.setString(14, proposal.status().name());
                        ps.setLong(15, proposal.createdAt());
                        ps.setLong(16, proposal.resolvedAt());
                        ps.executeUpdate();
                    }
                });
    }

    /** Finds a proposal by exact ID. */
    public Optional<MemoryChangeProposal> findById(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        return databaseManager.executeQuery(
                conn -> {
                    try (PreparedStatement ps =
                            conn.prepareStatement(
                                    "SELECT "
                                            + SELECT_COLUMNS
                                            + " FROM memory_change_proposals WHERE id = ?")) {
                        ps.setString(1, id.trim());
                        try (ResultSet rs = ps.executeQuery()) {
                            return rs.next() ? Optional.of(mapRow(rs)) : Optional.empty();
                        }
                    }
                });
    }

    /**
     * Finds a proposal matching an exact ID or unique ID prefix (e.g., an 8-char short ID from CLI
     * output).
     */
    public Optional<MemoryChangeProposal> findByIdOrPrefix(String idOrPrefix) {
        if (idOrPrefix == null || idOrPrefix.isBlank()) {
            return Optional.empty();
        }
        String trimmed = idOrPrefix.trim();
        Optional<MemoryChangeProposal> exact = findById(trimmed);
        if (exact.isPresent()) {
            return exact;
        }
        return databaseManager.executeQuery(
                conn -> {
                    try (PreparedStatement ps =
                            conn.prepareStatement(
                                    "SELECT "
                                            + SELECT_COLUMNS
                                            + " FROM memory_change_proposals WHERE id LIKE ?"
                                            + " ORDER BY created_at DESC LIMIT 2")) {
                        ps.setString(1, trimmed + "%");
                        try (ResultSet rs = ps.executeQuery()) {
                            if (!rs.next()) {
                                return Optional.empty();
                            }
                            MemoryChangeProposal first = mapRow(rs);
                            if (rs.next()) {
                                // Ambiguous prefix
                                return Optional.empty();
                            }
                            return Optional.of(first);
                        }
                    }
                });
    }

    /** Lists proposals with the given status ordered oldest-first for FIFO review. */
    public List<MemoryChangeProposal> listByStatus(MemoryChangeStatus status, int limit) {
        int safeLimit = Math.max(1, limit);
        return databaseManager.executeQuery(
                conn -> {
                    List<MemoryChangeProposal> results = new ArrayList<>();
                    try (PreparedStatement ps =
                            conn.prepareStatement(
                                    "SELECT "
                                            + SELECT_COLUMNS
                                            + " FROM memory_change_proposals WHERE status = ?"
                                            + " ORDER BY created_at ASC LIMIT ?")) {
                        ps.setString(1, status.name());
                        ps.setInt(2, safeLimit);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                results.add(mapRow(rs));
                            }
                        }
                    }
                    return results;
                });
    }

    /** Lists proposals for one agent with the given status ordered oldest-first. */
    public List<MemoryChangeProposal> listByAgentAndStatus(
            String agentId, MemoryChangeStatus status, int limit) {
        if (agentId == null || agentId.isBlank()) {
            return List.of();
        }
        int safeLimit = Math.max(1, limit);
        return databaseManager.executeQuery(
                conn -> {
                    List<MemoryChangeProposal> results = new ArrayList<>();
                    try (PreparedStatement ps =
                            conn.prepareStatement(
                                    "SELECT "
                                            + SELECT_COLUMNS
                                            + " FROM memory_change_proposals WHERE agent_id = ?"
                                            + " AND status = ? ORDER BY created_at ASC LIMIT ?")) {
                        ps.setString(1, agentId);
                        ps.setString(2, status.name());
                        ps.setInt(3, safeLimit);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                results.add(mapRow(rs));
                            }
                        }
                    }
                    return results;
                });
    }

    /** Lists most recently resolved or created proposals up to {@code limit}. */
    public List<MemoryChangeProposal> listRecent(int limit) {
        int safeLimit = Math.max(1, limit);
        return databaseManager.executeQuery(
                conn -> {
                    List<MemoryChangeProposal> results = new ArrayList<>();
                    try (PreparedStatement ps =
                            conn.prepareStatement(
                                    "SELECT "
                                            + SELECT_COLUMNS
                                            + " FROM memory_change_proposals"
                                            + " ORDER BY created_at DESC LIMIT ?")) {
                        ps.setInt(1, safeLimit);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                results.add(mapRow(rs));
                            }
                        }
                    }
                    return results;
                });
    }

    /** Counts proposals matching the specified status. */
    public int countByStatus(MemoryChangeStatus status) {
        return databaseManager.executeQuery(
                conn -> {
                    try (PreparedStatement ps =
                            conn.prepareStatement(
                                    "SELECT COUNT(*) FROM memory_change_proposals"
                                            + " WHERE status = ?")) {
                        ps.setString(1, status.name());
                        try (ResultSet rs = ps.executeQuery()) {
                            return rs.next() ? rs.getInt(1) : 0;
                        }
                    }
                });
    }

    /** Updates proposal resolution status, final committed content, and timestamp. */
    public void updateResolution(
            String id, MemoryChangeStatus status, String finalAfterContent, long resolvedAt) {
        databaseManager.executeTransaction(
                conn -> {
                    try (PreparedStatement ps =
                            conn.prepareStatement(
                                    """
                                    UPDATE memory_change_proposals
                                    SET status = ?, after_content = ?, resolved_at = ?
                                    WHERE id = ?
                                    """)) {
                        ps.setString(1, status.name());
                        ps.setString(2, finalAfterContent != null ? finalAfterContent : "");
                        ps.setLong(3, resolvedAt);
                        ps.setString(4, id);
                        ps.executeUpdate();
                    }
                });
    }

    private static MemoryChangeProposal mapRow(ResultSet rs) throws SQLException {
        return new MemoryChangeProposal(
                rs.getString("id"),
                rs.getString("agent_id"),
                rs.getString("project_id"),
                rs.getString("session_id"),
                MemoryChangeTier.valueOf(rs.getString("memory_tier")),
                MemoryChangeSource.valueOf(rs.getString("source")),
                MemoryChangeAction.valueOf(rs.getString("action")),
                rs.getString("target_key"),
                rs.getString("summary"),
                rs.getString("rationale"),
                rs.getString("before_content"),
                rs.getString("after_content"),
                rs.getString("payload_json"),
                MemoryChangeStatus.valueOf(rs.getString("status")),
                rs.getLong("created_at"),
                rs.getLong("resolved_at"));
    }
}
