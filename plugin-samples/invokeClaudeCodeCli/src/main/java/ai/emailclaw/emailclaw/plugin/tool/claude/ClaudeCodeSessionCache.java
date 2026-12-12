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
package ai.emailclaw.emailclaw.plugin.tool.claude;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Thread-safe, bounded LRU cache mapping Emailclaw session scope keys ({@code projectId::sessionId})
 * to discovered Claude Code CLI {@code session_id} identifiers.
 *
 * <p>Owned as a Pure DI instance by {@link InvokeClaudeCodeCliTool} rather than static global
 * state, guaranteeing strict cross-project and cross-session isolation while enabling seamless
 * multi-turn and post-timeout resumption.
 */
public class ClaudeCodeSessionCache {

    private static final Logger LOGGER = Logger.getLogger(ClaudeCodeSessionCache.class.getName());

    public static final int DEFAULT_MAX_ENTRIES = 1024;

    private final int maxEntries;
    private final Map<String, String> cache;

    /**
     * Constructs a session cache with the default capacity of {@value #DEFAULT_MAX_ENTRIES} entries.
     */
    public ClaudeCodeSessionCache() {
        this(DEFAULT_MAX_ENTRIES);
    }

    /**
     * Constructs a session cache with an explicit bounded LRU capacity.
     *
     * @param maxEntries Maximum number of session mappings retained before LRU eviction
     */
    public ClaudeCodeSessionCache(int maxEntries) {
        this.maxEntries = Math.max(16, maxEntries);
        this.cache =
                new LinkedHashMap<>(64, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                        return size() > ClaudeCodeSessionCache.this.maxEntries;
                    }
                };
    }

    /**
     * Retrieves the cached Claude Code {@code session_id} for the specified session scope key.
     *
     * @param scopeKey Session scope key ({@code projectId::sessionId})
     * @return Cached session ID, or {@code null} if absent
     */
    public synchronized String get(String scopeKey) {
        if (scopeKey == null || scopeKey.isBlank()) {
            return null;
        }
        return cache.get(scopeKey.trim());
    }

    /**
     * Stores or updates the Claude Code {@code session_id} for the specified session scope key.
     *
     * @param scopeKey Session scope key ({@code projectId::sessionId})
     * @param conversationId Non-blank Claude Code session ID
     */
    public synchronized void put(String scopeKey, String conversationId) {
        if (scopeKey == null || scopeKey.isBlank()) {
            return;
        }
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        String normalizedScope = scopeKey.trim();
        String normalizedId = conversationId.trim();
        String previous = cache.put(normalizedScope, normalizedId);
        if (!normalizedId.equals(previous)) {
            LOGGER.log(
                    Level.INFO,
                    "Cached Claude Code CLI session_id={0} for Emailclaw session scope={1}"
                            + " (previous={2})",
                    new Object[] {normalizedId, normalizedScope, previous});
        }
    }

    /**
     * Removes any cached session mapping for the specified session scope key.
     *
     * @param scopeKey Session scope key to invalidate
     */
    public synchronized void remove(String scopeKey) {
        if (scopeKey == null || scopeKey.isBlank()) {
            return;
        }
        String removed = cache.remove(scopeKey.trim());
        if (removed != null) {
            LOGGER.log(
                    Level.INFO,
                    "Cleared cached Claude Code CLI session_id={0} for session scope={1}",
                    new Object[] {removed, scopeKey.trim()});
        }
    }

    /**
     * Returns the current number of cached session mappings.
     *
     * @return Entry count
     */
    public synchronized int size() {
        return cache.size();
    }
}
