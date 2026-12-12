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
package ai.emailclaw.emailclaw.plugin.tool.opencode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

/**
 * Utility functions for Markdown code fence stripping, JSON Lines (NDJSON) aggregation,
 * and structured output parsing for the OpenCode CLI plugin.
 */
public final class OpencodeJsonUtils {

    private static final Logger LOGGER = Logger.getLogger(OpencodeJsonUtils.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private OpencodeJsonUtils() {}

    /**
     * Extracts clean, valid JSON from OpenCode CLI output, removing any Markdown code fences
     * (e.g. ```json ... ```) or converting newline-delimited JSON (NDJSON) event streams into a JSON array.
     *
     * @param rawOutput The raw text output from the OpenCode CLI process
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
     * Extracts the OpenCode session/conversation ID from raw stdout or NDJSON output.
     *
     * @param rawOutput Raw output text or NDJSON event lines
     * @return Extracted session ID, or {@code null} if not present
     */
    public static String extractConversationId(String rawOutput) {
        if (rawOutput == null || rawOutput.isBlank()) {
            return null;
        }
        String[] lines = rawOutput.split("\\R");
        for (int i = lines.length - 1; i >= 0; i--) {
            String trimmed = lines[i].trim();
            if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
                continue;
            }
            try {
                JsonNode node = MAPPER.readTree(trimmed);
                String id = extractConversationId(node);
                if (id != null) {
                    return id;
                }
            } catch (Exception ignored) {
                // Continue scanning remaining lines.
            }
        }
        return null;
    }

    /**
     * Extracts an OpenCode session/conversation ID from a parsed JSON node.
     *
     * <p>OpenCode NDJSON events expose {@code sessionID} at the top level and inside {@code part}.
     *
     * @param node Parsed JSON tree
     * @return Session ID if found, otherwise {@code null}
     */
    public static String extractConversationId(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isArray()) {
            for (int i = node.size() - 1; i >= 0; i--) {
                String nested = extractConversationId(node.get(i));
                if (nested != null) {
                    return nested;
                }
            }
            return null;
        }
        String direct =
                firstNonBlankField(
                        node,
                        "sessionID",
                        "sessionId",
                        "session_id",
                        "conversation_id",
                        "conversationId");
        if (direct != null) {
            return direct;
        }
        String[] nestedKeys = {"part", "session", "result", "data", "metadata"};
        for (String key : nestedKeys) {
            JsonNode child = node.get(key);
            if (child != null && child.isObject()) {
                String nested =
                        firstNonBlankField(
                                child,
                                "sessionID",
                                "sessionId",
                                "session_id",
                                "conversation_id",
                                "conversationId");
                if (nested != null) {
                    return nested;
                }
            }
        }
        return null;
    }

    private static String firstNonBlankField(JsonNode node, String... fieldNames) {
        for (String field : fieldNames) {
            JsonNode value = node.get(field);
            if (value != null && !value.isNull()) {
                String text = value.asString("");
                if (!text.isBlank()) {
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
     * Creates a standardized JSON error response with optional session continuation metadata.
     *
     * @param errorMessage Descriptive error message
     * @param exitCode Process exit code
     * @param conversationId Optional OpenCode session ID captured before failure
     * @param lastStageSummary Optional diagnostic summary of the last execution phase
     * @return JSON string representing the error
     */
    public static String createErrorJson(
            String errorMessage, int exitCode, String conversationId, String lastStageSummary) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("success", false);
        payload.put("error", errorMessage != null ? errorMessage : "Unknown error");
        payload.put("exitCode", exitCode);
        if (conversationId != null && !conversationId.isBlank()) {
            payload.put("conversation_id", conversationId);
        }
        if (lastStageSummary != null && !lastStageSummary.isBlank()) {
            payload.put("last_stage_summary", lastStageSummary);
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
     * Creates a structured timeout JSON response carrying the captured session ID, timeout budget,
     * and last stage summary so upper-layer orchestrators can gracefully resume the interrupted task.
     *
     * @param timeoutReason Dual-layer timeout classification ({@link
     *     OpencodeTimeoutReason#IDLE_TIMEOUT} or {@link OpencodeTimeoutReason#HARD_TIMEOUT})
     * @param errorMessage Descriptive timeout message
     * @param hardTimeoutSeconds Configured hard wall-clock timeout in seconds
     * @param idleTimeoutSeconds Configured inactivity idle timeout in seconds
     * @param conversationId Captured OpenCode session ID, if any
     * @param lastStageSummary Last observed execution stage summary, if any
     * @param partialOutput Optional partial text captured prior to termination
     * @return JSON string representing the timeout state
     */
    public static String createTimeoutJson(
            OpencodeTimeoutReason timeoutReason,
            String errorMessage,
            int hardTimeoutSeconds,
            int idleTimeoutSeconds,
            String conversationId,
            String lastStageSummary,
            String partialOutput) {
        Map<String, Object> payload = new LinkedHashMap<>();
        boolean resumable = conversationId != null && !conversationId.isBlank();
        payload.put("success", false);
        payload.put("timedOut", true);
        payload.put(
                "timeoutReason",
                timeoutReason != null
                        ? timeoutReason.name()
                        : OpencodeTimeoutReason.HARD_TIMEOUT.name());
        payload.put("resumable", resumable);
        payload.put("error", errorMessage != null ? errorMessage : "Execution timed out");
        payload.put("exitCode", -1);
        payload.put("hardTimeoutSeconds", hardTimeoutSeconds);
        payload.put("idleTimeoutSeconds", idleTimeoutSeconds);
        if (resumable) {
            payload.put("conversation_id", conversationId.trim());
        }
        if (lastStageSummary != null && !lastStageSummary.isBlank()) {
            payload.put("last_stage_summary", lastStageSummary.trim());
        }
        if (partialOutput != null && !partialOutput.isBlank()) {
            payload.put("partial_output", partialOutput);
        }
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
