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

import ai.emailclaw.emailclaw.service.memory.MemoryScope;
import ai.emailclaw.emailclaw.util.DateTimeUtils;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * SQLite implementation for structured memory notes, replacing disk-based memory/*.json.
 */
public class SqliteMemoryRepository {

    private static final Logger LOGGER = Logger.getLogger(SqliteMemoryRepository.class.getName());

    /**
     * Immutable representation of a persisted structured memory note including access telemetry
     * and lifecycle state.
     *
     * @param agentId agent identifier
     * @param projectId normalized project identifier or {@code GLOBAL}
     * @param scope memory scope
     * @param key unique note key
     * @param content note text content
     * @param createdAt creation timestamp in epoch millis
     * @param updatedAt last update timestamp in epoch millis
     * @param accessCount total search recall hits
     * @param lastAccessedAt last search recall timestamp in epoch millis
     * @param state lifecycle state ({@code ACTIVE} or {@code ARCHIVED})
     */
    public record MemoryNoteRecord(
            String agentId,
            String projectId,
            MemoryScope scope,
            String key,
            String content,
            long createdAt,
            long updatedAt,
            int accessCount,
            long lastAccessedAt,
            String state) {}

    /**
     * Composite primary-key tuple used to record batch access telemetry for memory recall hits.
     *
     * @param agentId agent identifier
     * @param projectId normalized project identifier
     * @param scope serialized scope name
     * @param key note key
     */
    public record MemoryAccessKey(String agentId, String projectId, String scope, String key) {}

    private final DatabaseManager databaseManager;

    public SqliteMemoryRepository(DatabaseManager databaseManager) {
        if (databaseManager == null) {
            throw new IllegalArgumentException("DatabaseManager cannot be null");
        }
        this.databaseManager = databaseManager;
        LOGGER.info("SqliteMemoryRepository initialized");
    }

    private String normalizeProject(MemoryScope scope, String projectId) {
        if (scope == MemoryScope.GLOBAL || projectId == null || projectId.isBlank()) {
            return "GLOBAL";
        }
        return projectId;
    }

    /**
     * Saves or updates a memory note in SQLite.
     *
     * @param agentId agent identifier
     * @param key unique note key
     * @param content serialized content
     * @param scope memory scope (GLOBAL or PROJECT)
     * @param projectId affiliated project ID
     */
    public void saveMemoryNote(
            String agentId, String key, String content, MemoryScope scope, String projectId) {
        if (agentId == null || agentId.isBlank() || key == null || key.isBlank()) {
            return;
        }
        String pId = normalizeProject(scope, projectId);
        long now = DateTimeUtils.currentTimeMillis();
        String sql =
                """
                INSERT INTO memory_notes (
                    agent_id, project_id, scope, key, content, created_at, updated_at,
                    access_count, last_accessed_at, state
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, 'ACTIVE')
                ON CONFLICT(agent_id, project_id, scope, key) DO UPDATE SET
                    content = excluded.content,
                    updated_at = excluded.updated_at,
                    last_accessed_at = excluded.last_accessed_at,
                    state = 'ACTIVE';
                """;
        String compositeId = agentId + "|" + pId + "|" + scope.name() + "|" + key;
        String safeContent = content != null ? content : "";
        databaseManager.executeTransaction(
                conn -> {
                    try (PreparedStatement ps = conn.prepareStatement(sql)) {
                        ps.setString(1, agentId);
                        ps.setString(2, pId);
                        ps.setString(3, scope.name());
                        ps.setString(4, key);
                        ps.setString(5, safeContent);
                        ps.setLong(6, now);
                        ps.setLong(7, now);
                        ps.setLong(8, now);
                        ps.executeUpdate();
                    }
                    upsertMemoryFts(
                            conn, compositeId, agentId, pId, scope.name(), key, safeContent);
                });
        LOGGER.log(
                Level.FINE,
                "Saved memory note: agent={0}, key={1}, scope={2}",
                new Object[] {agentId, key, scope});
    }

    /**
     * Reads a memory note content by key (only returns {@code ACTIVE} notes).
     *
     * @param agentId agent identifier
     * @param key unique note key
     * @param scope memory scope
     * @param projectId affiliated project ID
     * @return Optional string containing note content
     */
    public Optional<String> readMemoryNote(
            String agentId, String key, MemoryScope scope, String projectId) {
        if (agentId == null || agentId.isBlank() || key == null || key.isBlank()) {
            return Optional.empty();
        }
        String pId = normalizeProject(scope, projectId);
        String sql =
                """
                SELECT content
                FROM memory_notes
                WHERE agent_id = ? AND project_id = ? AND scope = ? AND key = ? AND state = 'ACTIVE'
                """;
        return databaseManager.executeQuery(
                conn -> {
                    try (PreparedStatement ps = conn.prepareStatement(sql)) {
                        ps.setString(1, agentId);
                        ps.setString(2, pId);
                        ps.setString(3, scope.name());
                        ps.setString(4, key);
                        try (ResultSet rs = ps.executeQuery()) {
                            if (rs.next()) {
                                return Optional.ofNullable(rs.getString("content"));
                            }
                        }
                    }
                    return Optional.empty();
                });
    }

    /**
     * Lists active memory note keys sorted by updated_at descending (recency-first).
     *
     * @param agentId agent identifier
     * @param scope memory scope
     * @param projectId affiliated project ID
     * @return list of note keys
     */
    public List<String> listMemoryNotes(String agentId, MemoryScope scope, String projectId) {
        if (agentId == null || agentId.isBlank()) {
            return new ArrayList<>();
        }
        String pId = normalizeProject(scope, projectId);
        String sql =
                """
                SELECT key
                FROM memory_notes
                WHERE agent_id = ? AND project_id = ? AND scope = ? AND state = 'ACTIVE'
                ORDER BY updated_at DESC
                """;
        return databaseManager.executeQuery(
                conn -> {
                    List<String> list = new ArrayList<>();
                    try (PreparedStatement ps = conn.prepareStatement(sql)) {
                        ps.setString(1, agentId);
                        ps.setString(2, pId);
                        ps.setString(3, scope.name());
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                list.add(rs.getString("key"));
                            }
                        }
                    }
                    return list;
                });
    }

    /**
     * Deletes a memory note.
     *
     * @param agentId agent identifier
     * @param key unique note key
     * @param scope memory scope
     * @param projectId affiliated project ID
     */
    public void deleteMemoryNote(String agentId, String key, MemoryScope scope, String projectId) {
        if (agentId == null || agentId.isBlank() || key == null || key.isBlank()) {
            return;
        }
        String pId = normalizeProject(scope, projectId);
        String sql =
                "DELETE FROM memory_notes WHERE agent_id = ? AND project_id = ? AND scope = ? AND"
                        + " key = ?";
        String compositeId = agentId + "|" + pId + "|" + scope.name() + "|" + key;
        databaseManager.executeTransaction(
                conn -> {
                    try (PreparedStatement ps = conn.prepareStatement(sql)) {
                        ps.setString(1, agentId);
                        ps.setString(2, pId);
                        ps.setString(3, scope.name());
                        ps.setString(4, key);
                        ps.executeUpdate();
                    }
                    try (PreparedStatement delFts =
                            conn.prepareStatement(
                                    "DELETE FROM memory_notes_fts WHERE note_id = ?")) {
                        delFts.setString(1, compositeId);
                        delFts.executeUpdate();
                    }
                });
        LOGGER.log(
                Level.INFO,
                "Deleted memory note: agent={0}, key={1}, scope={2}",
                new Object[] {agentId, key, scope});
    }

    /**
     * Lists proactive note keys (prefixed with proactive_) ordered by recency.
     *
     * @param agentId agent identifier
     * @param scope memory scope
     * @param projectId affiliated project ID
     * @return list of proactive note keys
     */
    public List<String> listProactiveKeys(String agentId, MemoryScope scope, String projectId) {
        if (agentId == null || agentId.isBlank()) {
            return new ArrayList<>();
        }
        String pId = normalizeProject(scope, projectId);
        String sql =
                """
                SELECT key
                FROM memory_notes
                WHERE agent_id = ? AND project_id = ? AND scope = ? AND key LIKE 'proactive_%'
                  AND state = 'ACTIVE'
                ORDER BY updated_at DESC
                """;
        return databaseManager.executeQuery(
                conn -> {
                    List<String> list = new ArrayList<>();
                    try (PreparedStatement ps = conn.prepareStatement(sql)) {
                        ps.setString(1, agentId);
                        ps.setString(2, pId);
                        ps.setString(3, scope.name());
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                list.add(rs.getString("key"));
                            }
                        }
                    }
                    return list;
                });
    }

    /**
     * Lists active note records with full telemetry for an agent, scope, and project.
     *
     * @param agentId agent identifier
     * @param scope memory scope
     * @param projectId affiliated project ID
     * @return list of {@link MemoryNoteRecord} sorted by recency
     */
    public List<MemoryNoteRecord> listNoteRecords(
            String agentId, MemoryScope scope, String projectId) {
        if (agentId == null || agentId.isBlank()) {
            return List.of();
        }
        String pId = normalizeProject(scope, projectId);
        String sql =
                """
                SELECT agent_id, project_id, scope, key, content, created_at, updated_at,
                       access_count, last_accessed_at, state
                FROM memory_notes
                WHERE agent_id = ? AND project_id = ? AND scope = ? AND state = 'ACTIVE'
                ORDER BY updated_at DESC
                """;
        return databaseManager.executeQuery(
                conn -> {
                    List<MemoryNoteRecord> list = new ArrayList<>();
                    try (PreparedStatement ps = conn.prepareStatement(sql)) {
                        ps.setString(1, agentId);
                        ps.setString(2, pId);
                        ps.setString(3, scope.name());
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                list.add(mapRecord(rs));
                            }
                        }
                    }
                    return list;
                });
    }

    /**
     * Lists archived memory notes for an agent ordered by updated_at descending.
     *
     * @param agentId agent identifier
     * @return archived {@link MemoryNoteRecord} entries
     */
    public List<MemoryNoteRecord> listArchivedNotes(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return List.of();
        }
        String sql =
                """
                SELECT agent_id, project_id, scope, key, content, created_at, updated_at,
                       access_count, last_accessed_at, state
                FROM memory_notes
                WHERE agent_id = ? AND state = 'ARCHIVED'
                ORDER BY updated_at DESC
                """;
        return databaseManager.executeQuery(
                conn -> {
                    List<MemoryNoteRecord> list = new ArrayList<>();
                    try (PreparedStatement ps = conn.prepareStatement(sql)) {
                        ps.setString(1, agentId);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                list.add(mapRecord(rs));
                            }
                        }
                    }
                    return list;
                });
    }

    /**
     * Counts currently {@code ACTIVE} notes for an agent within a scope and project.
     *
     * @param agentId agent identifier
     * @param scope memory scope
     * @param projectId affiliated project ID
     * @return count of active notes
     */
    public int countActiveNotes(String agentId, MemoryScope scope, String projectId) {
        if (agentId == null || agentId.isBlank()) {
            return 0;
        }
        String pId = normalizeProject(scope, projectId);
        String sql =
                """
                SELECT COUNT(*)
                FROM memory_notes
                WHERE agent_id = ? AND project_id = ? AND scope = ? AND state = 'ACTIVE'
                """;
        return databaseManager.executeQuery(
                conn -> {
                    try (PreparedStatement ps = conn.prepareStatement(sql)) {
                        ps.setString(1, agentId);
                        ps.setString(2, pId);
                        ps.setString(3, scope.name());
                        try (ResultSet rs = ps.executeQuery()) {
                            if (rs.next()) {
                                return rs.getInt(1);
                            }
                        }
                    }
                    return 0;
                });
    }

    /**
     * Increments {@code access_count} and refreshes {@code last_accessed_at} for retrieved memory
     * notes inside a single transaction.
     *
     * @param keys composite keys of accessed memory notes
     */
    public void recordAccessBatch(List<MemoryAccessKey> keys) {
        if (keys == null || keys.isEmpty()) {
            return;
        }
        long now = DateTimeUtils.currentTimeMillis();
        String sql =
                """
                UPDATE memory_notes
                SET access_count = access_count + 1,
                    last_accessed_at = ?
                WHERE agent_id = ? AND project_id = ? AND scope = ? AND key = ? AND state = 'ACTIVE'
                """;
        databaseManager.executeTransaction(
                conn -> {
                    try (PreparedStatement ps = conn.prepareStatement(sql)) {
                        for (MemoryAccessKey k : keys) {
                            ps.setLong(1, now);
                            ps.setString(2, k.agentId());
                            ps.setString(3, k.projectId());
                            ps.setString(4, k.scope());
                            ps.setString(5, k.key());
                            ps.addBatch();
                        }
                        ps.executeBatch();
                    }
                });
    }

    /**
     * Archives cold, low-access active notes older than {@code staleCutoffEpochMs} and removes
     * them from {@code memory_notes_fts} so stale facts stop polluting active recall.
     *
     * @param agentId agent identifier
     * @param staleCutoffEpochMs notes whose max(last_accessed_at, updated_at) is below this
     *     threshold become eligible for archiving
     * @param minAccessToProtect notes with {@code access_count >= minAccessToProtect} are protected
     *     from archiving
     * @return count of newly archived notes
     */
    public int archiveStaleNotes(String agentId, long staleCutoffEpochMs, int minAccessToProtect) {
        if (agentId == null || agentId.isBlank()) {
            return 0;
        }
        String selectSql =
                """
                SELECT project_id, scope, key
                FROM memory_notes
                WHERE agent_id = ?
                  AND state = 'ACTIVE'
                  AND access_count < ?
                  AND (CASE WHEN last_accessed_at > updated_at THEN last_accessed_at ELSE updated_at END) < ?
                """;
        AtomicInteger archivedHolder = new AtomicInteger(0);
        databaseManager.executeTransaction(
                conn -> {
                    List<MemoryAccessKey> toArchive = new ArrayList<>();
                    try (PreparedStatement sel = conn.prepareStatement(selectSql)) {
                        sel.setString(1, agentId);
                        sel.setInt(2, minAccessToProtect);
                        sel.setLong(3, staleCutoffEpochMs);
                        try (ResultSet rs = sel.executeQuery()) {
                            while (rs.next()) {
                                toArchive.add(
                                        new MemoryAccessKey(
                                                agentId,
                                                rs.getString("project_id"),
                                                rs.getString("scope"),
                                                rs.getString("key")));
                            }
                        }
                    }
                    if (toArchive.isEmpty()) {
                        return;
                    }
                    try (PreparedStatement upd =
                                    conn.prepareStatement(
                                            """
                                            UPDATE memory_notes
                                            SET state = 'ARCHIVED'
                                            WHERE agent_id = ? AND project_id = ? AND scope = ? AND key = ?
                                            """);
                            PreparedStatement delFts =
                                    conn.prepareStatement(
                                            "DELETE FROM memory_notes_fts WHERE note_id = ?")) {
                        for (MemoryAccessKey k : toArchive) {
                            upd.setString(1, k.agentId());
                            upd.setString(2, k.projectId());
                            upd.setString(3, k.scope());
                            upd.setString(4, k.key());
                            upd.addBatch();

                            String compositeId =
                                    k.agentId()
                                            + "|"
                                            + k.projectId()
                                            + "|"
                                            + k.scope()
                                            + "|"
                                            + k.key();
                            delFts.setString(1, compositeId);
                            delFts.addBatch();
                        }
                        upd.executeBatch();
                        delFts.executeBatch();
                    }
                    archivedHolder.set(toArchive.size());
                });
        int archived = archivedHolder.get();
        if (archived > 0) {
            LOGGER.log(
                    Level.INFO,
                    "Archived {0} stale memory note(s) for agent={1}",
                    new Object[] {archived, agentId});
        }
        return archived;
    }

    /**
     * Restores an archived memory note back to {@code ACTIVE} state and re-indexes it into
     * {@code memory_notes_fts}.
     *
     * @param agentId agent identifier
     * @param key note key
     * @param scope memory scope
     * @param projectId affiliated project ID
     * @return {@code true} if an archived note was found and restored
     */
    public boolean restoreArchivedNote(
            String agentId, String key, MemoryScope scope, String projectId) {
        if (agentId == null || agentId.isBlank() || key == null || key.isBlank()) {
            return false;
        }
        String pId = normalizeProject(scope, projectId);
        long now = DateTimeUtils.currentTimeMillis();
        String compositeId = agentId + "|" + pId + "|" + scope.name() + "|" + key;
        AtomicBoolean restoredHolder = new AtomicBoolean(false);
        databaseManager.executeTransaction(
                conn -> {
                    String content = null;
                    try (PreparedStatement sel =
                            conn.prepareStatement(
                                    """
                                    SELECT content
                                    FROM memory_notes
                                    WHERE agent_id = ? AND project_id = ? AND scope = ? AND key = ?
                                      AND state = 'ARCHIVED'
                                    """)) {
                        sel.setString(1, agentId);
                        sel.setString(2, pId);
                        sel.setString(3, scope.name());
                        sel.setString(4, key);
                        try (ResultSet rs = sel.executeQuery()) {
                            if (rs.next()) {
                                content = rs.getString("content");
                            }
                        }
                    }
                    if (content == null) {
                        return;
                    }
                    try (PreparedStatement upd =
                            conn.prepareStatement(
                                    """
                                    UPDATE memory_notes
                                    SET state = 'ACTIVE', last_accessed_at = ?
                                    WHERE agent_id = ? AND project_id = ? AND scope = ? AND key = ?
                                    """)) {
                        upd.setLong(1, now);
                        upd.setString(2, agentId);
                        upd.setString(3, pId);
                        upd.setString(4, scope.name());
                        upd.setString(5, key);
                        upd.executeUpdate();
                    }
                    upsertMemoryFts(conn, compositeId, agentId, pId, scope.name(), key, content);
                    restoredHolder.set(true);
                });
        boolean restored = restoredHolder.get();
        if (restored) {
            LOGGER.log(
                    Level.INFO,
                    "Restored archived memory note: agent={0}, key={1}, scope={2}",
                    new Object[] {agentId, key, scope});
        }
        return restored;
    }

    private static void upsertMemoryFts(
            Connection conn,
            String compositeId,
            String agentId,
            String pId,
            String scopeName,
            String key,
            String content)
            throws SQLException {
        String cjkTokens = CjkFtsTokenizer.tokenizeForIndex(key + " " + content);
        try (PreparedStatement del =
                conn.prepareStatement("DELETE FROM memory_notes_fts WHERE note_id = ?")) {
            del.setString(1, compositeId);
            del.executeUpdate();
        }
        try (PreparedStatement ins =
                conn.prepareStatement(
                        """
                        INSERT INTO memory_notes_fts
                            (note_id, agent_id, project_id, scope, note_key_raw, note_key, cjk_tokens)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """)) {
            ins.setString(1, compositeId);
            ins.setString(2, agentId);
            ins.setString(3, pId);
            ins.setString(4, scopeName);
            ins.setString(5, key);
            ins.setString(6, CjkFtsTokenizer.tokenizeForIndex(key));
            ins.setString(7, cjkTokens);
            ins.executeUpdate();
        }
    }

    private static MemoryNoteRecord mapRecord(ResultSet rs) throws SQLException {
        MemoryScope scope = MemoryScope.valueOf(rs.getString("scope"));
        return new MemoryNoteRecord(
                rs.getString("agent_id"),
                rs.getString("project_id"),
                scope,
                rs.getString("key"),
                rs.getString("content"),
                rs.getLong("created_at"),
                rs.getLong("updated_at"),
                rs.getInt("access_count"),
                rs.getLong("last_accessed_at"),
                rs.getString("state"));
    }
}
