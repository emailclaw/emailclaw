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
package ai.emailclaw.emailclaw.plugin.tool.antigravity;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Utility functions for JSON prompt decoration, Markdown code fence stripping, and structured output parsing
 * for the Antigravity CLI plugin.
 */
public final class AntigravityJsonUtils {

    private static final Logger LOGGER = Logger.getLogger(AntigravityJsonUtils.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Strict JSON output prompt suffix required for headless structured execution.
     */
    public static final String JSON_FORMAT_INSTRUCTION =
            "Please output the result strictly in valid JSON format without Markdown code block"
                    + " markers.";

    private AntigravityJsonUtils() {}

    /**
     * Appends the strict JSON format instruction to the end of the prompt if not already present.
     *
     * @param prompt The original user/agent prompt
     * @return The prompt guaranteed to end with the required JSON formatting instruction
     */
    public static String appendJsonFormatInstruction(String prompt) {
        if (prompt == null || prompt.isBlank()) {
            return JSON_FORMAT_INSTRUCTION;
        }
        String trimmed = prompt.trim();
        if (trimmed.endsWith(JSON_FORMAT_INSTRUCTION)) {
            return trimmed;
        }
        return trimmed + "\n\n" + JSON_FORMAT_INSTRUCTION;
    }

    /**
     * Extracts clean, valid JSON from CLI output, removing any accidental Markdown code blocks (e.g. ```json ... ```).
     *
     * @param rawOutput The raw text output from the CLI process
     * @return Clean JSON string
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

        // 2. Check if the stripped text is directly valid JSON
        try {
            JsonNode node = MAPPER.readTree(text);
            if (node != null) {
                return text;
            }
        } catch (Exception ignored) {
            // Continue scanning for nested/surrounded JSON structures
        }

        // 3. Scan for outermost JSON object { ... }
        int firstBrace = text.indexOf('{');
        int lastBrace = text.lastIndexOf('}');
        if (firstBrace != -1 && lastBrace > firstBrace) {
            String candidate = text.substring(firstBrace, lastBrace + 1).trim();
            try {
                JsonNode node = MAPPER.readTree(candidate);
                if (node != null) {
                    return candidate;
                }
            } catch (Exception ignored) {
                // Continue scanning
            }
        }

        // 4. Scan for outermost JSON array [ ... ]
        int firstBracket = text.indexOf('[');
        int lastBracket = text.lastIndexOf(']');
        if (firstBracket != -1 && lastBracket > firstBracket) {
            String candidate = text.substring(firstBracket, lastBracket + 1).trim();
            try {
                JsonNode node = MAPPER.readTree(candidate);
                if (node != null) {
                    return candidate;
                }
            } catch (Exception ignored) {
                // Continue scanning
            }
        }

        // 5. If not parseable as JSON, wrap raw text into a valid JSON object envelope
        try {
            return MAPPER.writeValueAsString(Map.of("success", true, "rawOutput", text));
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to wrap raw output into JSON envelope", e);
            return "{\"success\":true,\"rawOutput\":\"" + escapeJson(text) + "\"}";
        }
    }

    /**
     * Extracts the Antigravity CLI conversation/session ID from a JSON response string if present.
     *
     * <p>Checks standard field names ({@code conversation_id}, {@code conversationId},
     * {@code session_id}, {@code sessionId}) on a JSON object, or scans from the last element
     * backwards when the payload is a JSON array (e.g., aggregated stream-json events).
     *
     * @param jsonOutput Clean JSON string returned by the CLI
     * @return The extracted non-blank conversation/session ID, or {@code null} if absent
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
                    "Full payload was not a single JSON document; trying NDJSON line scan",
                    e);
        }

        // NDJSON fallback for multi-line stream-json output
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
     * Extracts the Antigravity CLI conversation/session ID from a parsed {@link JsonNode}.
     *
     * <p>Checks top-level keys as well as nested {@code result}, {@code step_update}, and {@code
     * init} event payloads emitted by {@code --output-format stream-json}.
     *
     * @param root Parsed JSON node (object or array)
     * @return Extracted non-blank conversation/session ID, or {@code null} if absent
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
            String[] nestedKeys = {"result", "step_update", "init"};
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
        String[] candidateKeys = {"conversation_id", "conversationId", "session_id", "sessionId"};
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
     * @param conversationId Captured Antigravity conversation ID, or {@code null}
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
     * Creates a structured JSON timeout payload preserving captured {@code conversation_id} and
     * stage summary so callers can resume the interrupted session gracefully.
     *
     * @param reason Timeout classification ({@link AntigravityTimeoutReason#IDLE_TIMEOUT} or {@link
     *     AntigravityTimeoutReason#HARD_TIMEOUT})
     * @param errorMessage Human-readable timeout diagnostic message
     * @param hardTimeoutSeconds Effective wall-clock hard timeout in seconds
     * @param idleTimeoutSeconds Effective inactivity heartbeat timeout in seconds
     * @param conversationId Captured Antigravity conversation ID, or {@code null}
     * @param lastStageSummary Last observed execution stage summary, or {@code null}
     * @param partialResponseTail Optional accumulated partial response text
     * @return Structured JSON string describing the timeout and resumption details
     */
    public static String createTimeoutJson(
            AntigravityTimeoutReason reason,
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
                reason != null ? reason.name() : AntigravityTimeoutReason.HARD_TIMEOUT.name());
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
        if (input == null) return "";
        return input.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\b", "\\b")
                .replace("\f", "\\f")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }
}
