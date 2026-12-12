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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

/**
 * Utility functions for Markdown code fence stripping, JSON Lines (NDJSON) aggregation,
 * and structured output parsing for the Claude Code CLI plugin.
 */
public final class ClaudeCodeJsonUtils {

    private static final Logger LOGGER = Logger.getLogger(ClaudeCodeJsonUtils.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ClaudeCodeJsonUtils() {}

    /**
     * Extracts clean, valid JSON from Claude Code CLI output, removing any Markdown code fences
     * (e.g. ```json ... ```) or converting newline-delimited JSON (NDJSON) event streams into a JSON array.
     *
     * @param rawOutput The raw text output from the Claude Code CLI process
     * @return Clean JSON string guaranteed to parse as valid JSON
     */
    public static String extractCleanJson(String rawOutput) {
        if (rawOutput == null || rawOutput.isBlank()) {
            return "{}";
        }
        String text = rawOutput.trim();

        // 1. Strip leading and trailing Markdown code fences
        if (text.startsWith("```")) {
            int firstNewline = text.indexOf('\n');
            if (firstNewline != -1) {
                text = text.substring(firstNewline + 1);
            }
            if (text.endsWith("```")) {
                text = text.substring(0, text.length() - 3).trim();
            }
        }

        // 2. Check if the stripped text is directly valid JSON (Object or Array)
        try {
            JsonNode node = MAPPER.readTree(text);
            if (node != null && (node.isObject() || node.isArray())) {
                return text;
            }
        } catch (Exception ignored) {
            // Continue scanning for alternative JSON structures
        }

        // 3. Check for newline-delimited JSON (NDJSON / JSON Lines) output
        String[] lines = text.split("\\R");
        if (lines.length > 1) {
            ArrayNode arrayNode = MAPPER.createArrayNode();
            boolean allLinesValidJson = true;
            int jsonLineCount = 0;
            for (String line : lines) {
                String trimmedLine = line.trim();
                if (trimmedLine.isEmpty()) {
                    continue;
                }
                try {
                    JsonNode lineNode = MAPPER.readTree(trimmedLine);
                    if (lineNode != null && (lineNode.isObject() || lineNode.isArray())) {
                        arrayNode.add(lineNode);
                        jsonLineCount++;
                    } else {
                        allLinesValidJson = false;
                        break;
                    }
                } catch (Exception e) {
                    allLinesValidJson = false;
                    break;
                }
            }
            if (allLinesValidJson && jsonLineCount > 0) {
                try {
                    return MAPPER.writeValueAsString(arrayNode);
                } catch (Exception ignored) {
                    // Fall through
                }
            }
        }

        // 4. Scan for outermost JSON object { ... }
        int firstBrace = text.indexOf('{');
        int lastBrace = text.lastIndexOf('}');
        if (firstBrace != -1 && lastBrace > firstBrace) {
            String candidate = text.substring(firstBrace, lastBrace + 1).trim();
            try {
                JsonNode node = MAPPER.readTree(candidate);
                if (node != null && node.isObject()) {
                    return candidate;
                }
            } catch (Exception ignored) {
                // Continue scanning
            }
        }

        // 5. Scan for outermost JSON array [ ... ]
        int firstBracket = text.indexOf('[');
        int lastBracket = text.lastIndexOf(']');
        if (firstBracket != -1 && lastBracket > firstBracket) {
            String candidate = text.substring(firstBracket, lastBracket + 1).trim();
            try {
                JsonNode node = MAPPER.readTree(candidate);
                if (node != null && node.isArray()) {
                    return candidate;
                }
            } catch (Exception ignored) {
                // Continue scanning
            }
        }

        // 6. If not parseable as JSON, wrap raw text into a valid JSON object envelope
        try {
            return MAPPER.writeValueAsString(Map.of("success", true, "rawOutput", text));
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to wrap raw output into JSON envelope", e);
            return "{\"success\":true,\"rawOutput\":\"" + escapeJson(text) + "\"}";
        }
    }

    /**
     * Extracts the Claude Code CLI session/conversation ID from a JSON response string if present.
     *
     * <p>Checks standard field names ({@code session_id}, {@code sessionId},
     * {@code conversation_id}, {@code conversationId}) on a JSON object, or scans from the last
     * element backwards when the payload is a JSON array (e.g., aggregated stream-json events).
     *
     * @param jsonOutput Clean JSON string returned by the CLI
     * @return The extracted non-blank session/conversation ID, or {@code null} if absent
     */
    public static String extractConversationId(String jsonOutput) {
        if (jsonOutput == null || jsonOutput.isBlank()) {
            return null;
        }
        try {
            JsonNode root = MAPPER.readTree(jsonOutput);
            String id = extractConversationId(root);
            if (id != null) {
                return id;
            }
        } catch (Exception e) {
            LOGGER.log(
                    Level.FINE,
                    "Full Claude payload was not a single JSON document; trying NDJSON line scan",
                    e);
        }

        String[] lines = jsonOutput.split("\\r?\\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].trim();
            if (!line.startsWith("{")) {
                continue;
            }
            try {
                JsonNode lineNode = MAPPER.readTree(line);
                String id = extractConversationId(lineNode);
                if (id != null) {
                    return id;
                }
            } catch (Exception ignored) {
                // Ignore malformed partial line
            }
        }
        return null;
    }

    /**
     * Extracts the Claude Code CLI session/conversation ID from a parsed {@link JsonNode}.
     *
     * <p>Checks top-level keys as well as nested {@code message}, {@code result}, and {@code
     * system} objects emitted by {@code claude -p --output-format stream-json --verbose}.
     *
     * @param root Parsed JSON node (object or array)
     * @return Extracted non-blank session/conversation ID, or {@code null} if absent
     */
    public static String extractConversationId(JsonNode root) {
        if (root == null) {
            return null;
        }
        if (root.isObject()) {
            String direct = readConversationIdFromObject(root);
            if (direct != null) {
                return direct;
            }
            String[] nestedKeys = {"message", "result", "system"};
            for (String nestedKey : nestedKeys) {
                JsonNode nested = root.get(nestedKey);
                if (nested != null && nested.isObject()) {
                    String nestedId = readConversationIdFromObject(nested);
                    if (nestedId != null) {
                        return nestedId;
                    }
                }
            }
            return null;
        }
        if (root.isArray()) {
            for (int i = root.size() - 1; i >= 0; i--) {
                JsonNode element = root.get(i);
                if (element != null && element.isObject()) {
                    String id = extractConversationId(element);
                    if (id != null) {
                        return id;
                    }
                }
            }
        }
        return null;
    }

    private static String readConversationIdFromObject(JsonNode node) {
        String[] candidateKeys = {"session_id", "sessionId", "conversation_id", "conversationId"};
        for (String key : candidateKeys) {
            JsonNode value = node.get(key);
            if (value != null && value.isString()) {
                String text = value.asString();
                if (text != null && !text.isBlank()) {
                    return text.trim();
                }
            }
        }
        return null;
    }

    /**
     * Creates a standardized JSON error response.
     *
     * @param errorMessage Descriptive error message
     * @param exitCode Process exit code
     * @return JSON string representing the error
     */
    public static String createErrorJson(String errorMessage, int exitCode) {
        return createErrorJson(errorMessage, exitCode, null, null);
    }

    /**
     * Creates a standardized JSON error response with optional resumable session context.
     *
     * @param errorMessage Descriptive error message
     * @param exitCode Process exit code
     * @param conversationId Captured Claude Code session ID, or {@code null}
     * @param lastStageSummary Last observed execution stage summary, or {@code null}
     * @return JSON string representing the error and recovery context
     */
    public static String createErrorJson(
            String errorMessage, int exitCode, String conversationId, String lastStageSummary) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("success", false);
        payload.put("error", errorMessage != null ? errorMessage : "Unknown error");
        payload.put("exitCode", exitCode);
        boolean resumable = conversationId != null && !conversationId.isBlank();
        payload.put("resumable", resumable);
        if (resumable) {
            payload.put("conversation_id", conversationId.trim());
        }
        if (lastStageSummary != null && !lastStageSummary.isBlank()) {
            payload.put("last_stage_summary", lastStageSummary.trim());
        }
        try {
            return MAPPER.writeValueAsString(payload);
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to serialize error response to JSON", e);
            return "{\"success\":false,\"error\":\""
                    + escapeJson(errorMessage)
                    + "\",\"exitCode\":"
                    + exitCode
                    + "}";
        }
    }

    /**
     * Creates a structured JSON timeout payload preserving captured {@code session_id} (surfaced as
     * {@code conversation_id}) and stage summary so callers can resume the interrupted session.
     *
     * @param reason Timeout classification ({@link ClaudeCodeTimeoutReason#IDLE_TIMEOUT} or {@link
     *     ClaudeCodeTimeoutReason#HARD_TIMEOUT})
     * @param errorMessage Human-readable timeout diagnostic message
     * @param hardTimeoutSeconds Effective wall-clock hard timeout in seconds
     * @param idleTimeoutSeconds Effective inactivity heartbeat timeout in seconds
     * @param conversationId Captured Claude Code session ID, or {@code null}
     * @param lastStageSummary Last observed execution stage summary, or {@code null}
     * @param partialResponseTail Optional accumulated partial response text
     * @return Structured JSON string describing the timeout and resumption details
     */
    public static String createTimeoutJson(
            ClaudeCodeTimeoutReason reason,
            String errorMessage,
            int hardTimeoutSeconds,
            int idleTimeoutSeconds,
            String conversationId,
            String lastStageSummary,
            String partialResponseTail) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("success", false);
        payload.put("timedOut", true);
        payload.put(
                "timeoutReason",
                reason != null ? reason.name() : ClaudeCodeTimeoutReason.HARD_TIMEOUT.name());
        boolean resumable = conversationId != null && !conversationId.isBlank();
        payload.put("resumable", resumable);
        if (resumable) {
            payload.put("conversation_id", conversationId.trim());
        }
        if (lastStageSummary != null && !lastStageSummary.isBlank()) {
            payload.put("last_stage_summary", lastStageSummary.trim());
        }
        if (partialResponseTail != null && !partialResponseTail.isBlank()) {
            String trimmedTail = partialResponseTail.trim();
            if (trimmedTail.length() > 1000) {
                trimmedTail = "..." + trimmedTail.substring(trimmedTail.length() - 1000);
            }
            payload.put("partial_response_tail", trimmedTail);
        }
        payload.put("hardTimeoutSeconds", hardTimeoutSeconds);
        payload.put("idleTimeoutSeconds", idleTimeoutSeconds);
        payload.put("exitCode", -1);
        payload.put("error", errorMessage != null ? errorMessage : "Execution timed out.");
        try {
            return MAPPER.writeValueAsString(payload);
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to serialize timeout response to JSON", e);
            return createErrorJson(errorMessage, -1, conversationId, lastStageSummary);
        }
    }

    private static String escapeJson(String input) {
        if (input == null) {
            return "";
        }
        return input.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\b", "\\b")
                .replace("\f", "\\f")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }
}
