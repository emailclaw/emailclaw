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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.emailclaw.emailclaw.model.AgentConfiguration;
import ai.emailclaw.emailclaw.model.ProjectInfo;
import ai.emailclaw.emailclaw.plugin.PluginRegistry;
import ai.emailclaw.emailclaw.plugin.PluginStatus;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Unit tests for {@link InvokeClaudeCodeCliTool} and {@link InvokeClaudeCodeCliPlugin}.
 */
class InvokeClaudeCodeCliToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName(
            "Tool invocation should pass prompt, model, permissionMode, and working directory,"
                    + " returning ToolResultBlock")
    void testToolExecutionSuccess() throws Exception {
        AtomicReference<ClaudeCodeExecutionRequest> capturedRequest = new AtomicReference<>();

        ClaudeCodeProcessRunner mockRunner =
                request -> {
                    capturedRequest.set(request);
                    return new ClaudeCodeExecutionResult(
                            0,
                            "```json\n"
                                    + "{\"session_id\":\"claude-sess-1\",\"status\":\"completed\","
                                    + "\"modifiedFiles\":[\"App.java\"]}\n"
                                    + "```",
                            "",
                            false,
                            true,
                            null);
                };

        InvokeClaudeCodeCliTool tool = new InvokeClaudeCodeCliTool(null, mockRunner, "claude", 120);

        ToolResultBlock resultBlock =
                tool.invokeClaudeCodeCli(
                        "Refactor App.java to improve logging",
                        null,
                        "sonnet",
                        "High",
                        "bypassPermissions",
                        60,
                        null,
                        true,
                        null);

        assertNotNull(resultBlock);
        assertEquals(ToolResultState.SUCCESS, resultBlock.getState());
        ClaudeCodeExecutionRequest req = capturedRequest.get();
        assertNotNull(req);
        assertEquals("claude", req.cliPath());
        assertEquals("Refactor App.java to improve logging", req.prompt());
        assertNotNull(req.workingDirectory());
        assertEquals("sonnet", req.model());
        assertEquals("high", req.effort());
        assertEquals("bypassPermissions", req.permissionMode());
        assertEquals(60, req.hardTimeoutSeconds());
        assertTrue(req.continueLastSession());
        assertNull(req.conversation());
        assertEquals(0, resultBlock.getMetadata().get("exitCode"));
        assertEquals(false, resultBlock.getMetadata().get("timedOut"));
        assertEquals("claude-sess-1", resultBlock.getMetadata().get("conversationId"));

        assertFalse(resultBlock.getOutput().isEmpty());
        String outputText = ((TextBlock) resultBlock.getOutput().get(0)).getText();
        JsonNode node = MAPPER.readTree(outputText);
        assertEquals("claude-sess-1", node.get("session_id").asString());
        assertEquals("completed", node.get("status").asString());
        assertEquals("App.java", node.get("modifiedFiles").get(0).asString());

        // Default continue_last_session (null -> false) for strict session isolation
        tool.invokeClaudeCodeCli(
                "Refactor App.java to improve logging",
                null,
                "  ",
                "  ",
                "bypassPermissions",
                60,
                null,
                null,
                null);
        assertFalse(capturedRequest.get().continueLastSession());
        assertNull(capturedRequest.get().model());
        assertNull(capturedRequest.get().effort());
        assertNull(capturedRequest.get().conversation());

        // Explicit conversation ID overrides continue_last_session (never passes -c)
        tool.invokeClaudeCodeCli(
                "Follow up",
                null,
                "opus",
                " MAX ",
                "bypassPermissions",
                60,
                null,
                true,
                "  claude-sess-1  ");
        assertFalse(capturedRequest.get().continueLastSession());
        assertEquals("claude-sess-1", capturedRequest.get().conversation());
        assertEquals("opus", capturedRequest.get().model());
        assertEquals("max", capturedRequest.get().effort());
    }

    @Test
    @DisplayName(
            "Tool invocation should handle timeout gracefully with resumable session_id and stage"
                    + " summary")
    void testToolTimeoutHandling() throws Exception {
        ClaudeCodeStreamSummary summary =
                new ClaudeCodeStreamSummary(
                        "claude-timeout-42",
                        null,
                        null,
                        null,
                        null,
                        "Partial Claude output",
                        "assistant",
                        "tool_use",
                        "ACTIVE",
                        "Bash",
                        3,
                        4,
                        1,
                        "Assistant tool_use [Bash] ACTIVE");
        ClaudeCodeProcessRunner timeoutRunner =
                request -> {
                    if (request.onConversationIdDiscovered() != null) {
                        request.onConversationIdDiscovered().accept("claude-timeout-42");
                    }
                    return new ClaudeCodeExecutionResult(
                            -1,
                            "",
                            "Process killed due to timeout",
                            true,
                            false,
                            "Claude Code CLI execution timed out after "
                                    + request.hardTimeoutSeconds()
                                    + " seconds.",
                            ClaudeCodeTimeoutReason.HARD_TIMEOUT,
                            "claude-timeout-42",
                            "Assistant tool_use [Bash] ACTIVE",
                            summary);
                };

        InvokeClaudeCodeCliTool tool =
                new InvokeClaudeCodeCliTool(null, timeoutRunner, "claude", 10);
        ToolResultBlock errorBlock =
                tool.invokeClaudeCodeCli(
                        "Long running claude task", null, null, null, null, 10, null, null, null);

        assertNotNull(errorBlock);
        assertEquals(ToolResultState.ERROR, errorBlock.getState());
        assertEquals(true, errorBlock.getMetadata().get("timedOut"));
        assertEquals("HARD_TIMEOUT", errorBlock.getMetadata().get("timeoutReason"));
        assertEquals(true, errorBlock.getMetadata().get("resumable"));
        assertEquals("claude-timeout-42", errorBlock.getMetadata().get("conversationId"));
        assertEquals(
                "Assistant tool_use [Bash] ACTIVE",
                errorBlock.getMetadata().get("lastStageSummary"));
        assertEquals(-1, errorBlock.getMetadata().get("exitCode"));

        String outputText = ((TextBlock) errorBlock.getOutput().get(0)).getText();
        JsonNode node = MAPPER.readTree(outputText);
        assertFalse(node.get("success").asBoolean());
        assertTrue(node.get("timedOut").asBoolean());
        assertTrue(node.get("resumable").asBoolean());
        assertEquals("claude-timeout-42", node.get("conversation_id").asString());
        assertTrue(node.get("error").asString().contains("timed out"));
        assertEquals(-1, node.get("exitCode").asInt());
    }

    @Test
    @DisplayName("Tool should reject empty prompts immediately with error ToolResultBlock")
    void testEmptyPromptHandling() throws Exception {
        InvokeClaudeCodeCliTool tool = new InvokeClaudeCodeCliTool(null);
        ToolResultBlock errorBlock =
                tool.invokeClaudeCodeCli("   ", null, null, null, null, null, null, false, null);

        assertNotNull(errorBlock);
        assertEquals(ToolResultState.ERROR, errorBlock.getState());
        assertEquals(-1, errorBlock.getMetadata().get("exitCode"));

        String outputText = ((TextBlock) errorBlock.getOutput().get(0)).getText();
        JsonNode node = MAPPER.readTree(outputText);
        assertFalse(node.get("success").asBoolean());
        assertTrue(node.get("error").asString().contains("empty"));
    }

    @Test
    @DisplayName("Tool should reject unsupported effort values with error ToolResultBlock")
    void testInvalidEffortHandling() throws Exception {
        InvokeClaudeCodeCliTool tool = new InvokeClaudeCodeCliTool(null);
        ToolResultBlock errorBlock =
                tool.invokeClaudeCodeCli(
                        "Check effort", null, null, "ultra", null, null, null, false, null);

        assertNotNull(errorBlock);
        assertEquals(ToolResultState.ERROR, errorBlock.getState());
        assertEquals(-1, errorBlock.getMetadata().get("exitCode"));

        String outputText = ((TextBlock) errorBlock.getOutput().get(0)).getText();
        JsonNode node = MAPPER.readTree(outputText);
        assertFalse(node.get("success").asBoolean());
        assertTrue(node.get("error").asString().contains("Invalid effort value"));
    }

    @Test
    @DisplayName("Plugin registration and lifecycle test")
    void testPluginRegistration() {
        InvokeClaudeCodeCliPlugin plugin = new InvokeClaudeCodeCliPlugin();
        PluginRegistry registry = new PluginRegistry();

        assertEquals("emailclaw-plugin-tool-invokeClaudeCodeCli", plugin.id());
        assertEquals("Invoke Claude Code CLI", plugin.displayName());
        assertEquals("invokeClaudeCodeCli", plugin.getToolName());

        plugin.register(registry);
        assertTrue(
                registry.getTools().containsKey("invokeClaudeCodeCli"),
                "Registry must contain invokeClaudeCodeCli tool");

        plugin.initialize(null);
        assertEquals(PluginStatus.Phase.INITIALIZED, plugin.status().phase());

        plugin.start();
        assertEquals(PluginStatus.Phase.ERROR, plugin.status().phase()); // Context is null in test

        plugin.stop();
        assertEquals(PluginStatus.Phase.STOPPED, plugin.status().phase());
    }

    @Test
    @DisplayName("Clean JSON extraction should handle pure JSON, markdown, NDJSON, and raw text")
    void testExtractCleanJson() throws Exception {
        // Plain JSON object
        String plain = "{\"status\":\"ok\"}";
        assertEquals(plain, ClaudeCodeJsonUtils.extractCleanJson(plain));

        // Markdown JSON
        String md = "```json\n{\"answer\": 42}\n```";
        assertEquals("{\"answer\": 42}", ClaudeCodeJsonUtils.extractCleanJson(md));

        // Markdown without json tag
        String mdRaw = "```\n{\"foo\": \"bar\"}\n```";
        assertEquals("{\"foo\": \"bar\"}", ClaudeCodeJsonUtils.extractCleanJson(mdRaw));

        // NDJSON (JSON Lines)
        String ndjson = "{\"type\":\"turn_start\"}\n{\"type\":\"turn_end\"}";
        String ndjsonResult = ClaudeCodeJsonUtils.extractCleanJson(ndjson);
        JsonNode ndjsonNode = MAPPER.readTree(ndjsonResult);
        assertTrue(ndjsonNode.isArray());
        assertEquals(2, ndjsonNode.size());

        // Mixed text surrounding JSON object
        String surrounded = "Output:\n{\"result\":123}\nDone";
        assertEquals("{\"result\":123}", ClaudeCodeJsonUtils.extractCleanJson(surrounded));

        // Plain raw text fallback
        String raw = "Plain text output from claude";
        String rawJson = ClaudeCodeJsonUtils.extractCleanJson(raw);
        JsonNode rawNode = MAPPER.readTree(rawJson);
        assertTrue(rawNode.get("success").asBoolean());
        assertEquals("Plain text output from claude", rawNode.get("rawOutput").asString());
    }

    @Test
    @DisplayName(
            "DefaultClaudeCodeProcessRunner buildCommand should correctly construct claude -p CLI"
                    + " arguments with --output-format stream-json --verbose")
    void testDefaultClaudeCodeProcessRunnerBuildCommand() {
        DefaultClaudeCodeProcessRunner runner = new DefaultClaudeCodeProcessRunner(path -> path);

        // 1. Standard prompt without model or permissionMode, continueLastSession = false
        List<String> cmd1 = runner.buildCommand("claude", "fix bug", null, null, null, false);
        assertEquals(
                List.of("claude", "-p", "--output-format", "stream-json", "--verbose", "fix bug"),
                cmd1);

        // 2. Prompt with model and permissionMode, continueLastSession = false
        List<String> cmd2 =
                runner.buildCommand(
                        "claude",
                        "add feature",
                        "claude-sonnet-5",
                        "bypassPermissions",
                        null,
                        false);
        assertEquals(
                List.of(
                        "claude",
                        "-p",
                        "--output-format",
                        "stream-json",
                        "--verbose",
                        "--model",
                        "claude-sonnet-5",
                        "--permission-mode",
                        "bypassPermissions",
                        "add feature"),
                cmd2);

        // 3. Extra arguments with --verbose already present should not duplicate --verbose
        List<String> cmd3 =
                runner.buildCommand(
                        "/custom/claude",
                        "review code",
                        null,
                        null,
                        "--verbose --dangerously-skip-permissions",
                        false);
        assertEquals(
                List.of(
                        "/custom/claude",
                        "-p",
                        "--output-format",
                        "stream-json",
                        "--verbose",
                        "--dangerously-skip-permissions",
                        "review code"),
                cmd3);

        // 4. Explicit --output-format text override does not inject --verbose
        List<String> cmdText =
                runner.buildCommand("claude", "plain", null, null, "--output-format text", false);
        assertEquals(List.of("claude", "-p", "--output-format", "text", "plain"), cmdText);

        // 5. Explicit continueLastSession = true appends -c
        List<String> cmd4 =
                runner.buildCommand("claude", "continue task", "sonnet", null, null, true);
        assertEquals(
                List.of(
                        "claude",
                        "-c",
                        "-p",
                        "--output-format",
                        "stream-json",
                        "--verbose",
                        "--model",
                        "sonnet",
                        "continue task"),
                cmd4);

        // 6. Extra args containing -c and -p should avoid duplicate flags
        List<String> cmd5 =
                runner.buildCommand("claude", "continue task", null, null, "-c -p", true);
        assertEquals(
                List.of(
                        "claude",
                        "--output-format",
                        "stream-json",
                        "--verbose",
                        "-c",
                        "-p",
                        "continue task"),
                cmd5);

        // 7. Explicit conversation ID (--resume), model, and effort omit -c
        List<String> cmd6 =
                runner.buildCommand(
                        "claude",
                        "resume task",
                        "opus",
                        "xhigh",
                        "bypassPermissions",
                        null,
                        true,
                        "sess-abc-123");
        assertEquals(
                List.of(
                        "claude",
                        "--resume",
                        "sess-abc-123",
                        "-p",
                        "--output-format",
                        "stream-json",
                        "--verbose",
                        "--model",
                        "opus",
                        "--effort",
                        "xhigh",
                        "--permission-mode",
                        "bypassPermissions",
                        "resume task"),
                cmd6);

        // 8. Explicit conversation ID strips conflicting -c from extra_args and deduplicates
        // --effort
        List<String> cmd7 =
                runner.buildCommand(
                        "claude",
                        "resume clean",
                        null,
                        "high",
                        null,
                        "-c --effort=max --verbose",
                        true,
                        "sess-xyz-99");
        assertEquals(
                List.of(
                        "claude",
                        "--resume",
                        "sess-xyz-99",
                        "-p",
                        "--output-format",
                        "stream-json",
                        "--effort=max",
                        "--verbose",
                        "resume clean"),
                cmd7);

        // 9. --resume in extra_args suppresses -c
        List<String> cmd8 =
                runner.buildCommand(
                        "claude",
                        "extra resume",
                        null,
                        null,
                        null,
                        "--resume sess-extra",
                        true,
                        null);
        assertEquals(
                List.of(
                        "claude",
                        "-p",
                        "--output-format",
                        "stream-json",
                        "--verbose",
                        "--resume",
                        "sess-extra",
                        "extra resume"),
                cmd8);
    }

    @Test
    @DisplayName(
            "Tool invocation should isolate new sessions by default, auto-resume within the same"
                    + " Emailclaw session, and honor explicit -c / new_session overrides")
    void testSessionIsolationAndResumptionRules() {
        AtomicReference<ClaudeCodeExecutionRequest> captured = new AtomicReference<>();
        AtomicInteger callSeq = new AtomicInteger(0);
        ClaudeCodeProcessRunner mockRunner =
                request -> {
                    captured.set(request);
                    int seq = callSeq.incrementAndGet();
                    String sessId = "claude-seq-" + seq;
                    if (request.onConversationIdDiscovered() != null) {
                        request.onConversationIdDiscovered().accept(sessId);
                    }
                    return new ClaudeCodeExecutionResult(
                            0,
                            "{\"type\":\"result\",\"session_id\":\"" + sessId + "\"}",
                            "",
                            false,
                            true,
                            null,
                            ClaudeCodeTimeoutReason.NONE,
                            sessId,
                            "Completed with status=SUCCESS",
                            null);
                };

        InvokeClaudeCodeCliTool tool =
                new InvokeClaudeCodeCliTool(
                        null, mockRunner, "claude", 1800, 180, new ClaudeCodeSessionCache());

        ProjectInfo projectA = new ProjectInfo();
        projectA.setId("proj-a");
        RuntimeContext sessionA1 =
                RuntimeContext.builder()
                        .sessionId("sess-1")
                        .put(ProjectInfo.class, projectA)
                        .build();

        // 1. First call -> strict isolation
        tool.invokeClaudeCodeCli(
                sessionA1,
                "First prompt in proj-a/sess-1",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
        assertFalse(captured.get().continueLastSession());
        assertNull(captured.get().conversation());

        // 2. Second call in same session -> auto-resumes cached claude-seq-1
        tool.invokeClaudeCodeCli(
                sessionA1,
                "Follow-up in proj-a/sess-1",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
        assertFalse(captured.get().continueLastSession());
        assertEquals("claude-seq-1", captured.get().conversation());

        // 3. Different session in same project -> isolated fresh session
        RuntimeContext sessionA2 =
                RuntimeContext.builder()
                        .sessionId("sess-2")
                        .put(ProjectInfo.class, projectA)
                        .build();
        tool.invokeClaudeCodeCli(
                sessionA2,
                "First prompt in proj-a/sess-2",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
        assertFalse(captured.get().continueLastSession());
        assertNull(captured.get().conversation());

        // 4. Explicit new_session=true resets cache and starts fresh
        tool.invokeClaudeCodeCli(
                sessionA1,
                "Reset in proj-a/sess-1",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                true);
        assertFalse(captured.get().continueLastSession());
        assertNull(captured.get().conversation());

        // 5. Explicit continue_last_session=true passes -c
        tool.invokeClaudeCodeCli(
                sessionA2,
                "External continue",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                true,
                null,
                null);
        assertTrue(captured.get().continueLastSession());
        assertNull(captured.get().conversation());
    }

    @Test
    @DisplayName(
            "Tool should dynamically inherit hard timeout from"
                    + " AgentConfiguration.effectiveTaskExecutionTimeoutSeconds")
    void testDynamicHardTimeoutInheritance() {
        AtomicReference<ClaudeCodeExecutionRequest> captured = new AtomicReference<>();
        ClaudeCodeProcessRunner mockRunner =
                request -> {
                    captured.set(request);
                    return new ClaudeCodeExecutionResult(
                            0,
                            "{\"type\":\"result\",\"subtype\":\"success\"}",
                            "",
                            false,
                            true,
                            null);
                };

        InvokeClaudeCodeCliTool tool =
                new InvokeClaudeCodeCliTool(
                        null, mockRunner, "claude", 1800, 180, new ClaudeCodeSessionCache());

        AgentConfiguration config = new AgentConfiguration();
        config.setTaskExecutionTimeoutSeconds(1200);
        RuntimeContext runtimeContext =
                RuntimeContext.builder()
                        .sessionId("sess-timeout")
                        .put(AgentConfiguration.class, config)
                        .build();

        tool.invokeClaudeCodeCli(
                runtimeContext,
                "Check inherited timeout",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
        assertEquals(1200, captured.get().hardTimeoutSeconds());
        assertEquals(180, captured.get().idleTimeoutSeconds());
    }

    @Test
    @DisplayName(
            "ClaudeCodeStreamEventParser should capture session_id immediately and track tool"
                    + " calls")
    void testStreamEventParser() {
        AtomicReference<String> immediateId = new AtomicReference<>();
        ClaudeCodeStreamEventParser parser = new ClaudeCodeStreamEventParser(immediateId::set);

        assertFalse(parser.acceptLine("  "));
        assertTrue(
                parser.acceptLine(
                        "{\"type\":\"system\",\"subtype\":\"init\",\"session_id\":\"claude-stream-99\",\"model\":\"sonnet\"}"));
        assertEquals("claude-stream-99", immediateId.get());

        assertTrue(
                parser.acceptLine(
                        "{\"type\":\"assistant\",\"session_id\":\"claude-stream-99\",\"message\":{\"content\":[{\"type\":\"tool_use\",\"id\":\"tu_1\",\"name\":\"Bash\",\"input\":{}}]}}"));
        assertTrue(
                parser.acceptLine(
                        "{\"type\":\"user\",\"session_id\":\"claude-stream-99\",\"message\":{\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"tu_1\",\"is_error\":false}]}}"));
        assertTrue(
                parser.acceptLine(
                        "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"session_id\":\"claude-stream-99\",\"result\":\"Done\"}"));

        ClaudeCodeStreamSummary summary = parser.snapshot();
        assertEquals("claude-stream-99", summary.conversationId());
        assertEquals("SUCCESS", summary.terminalStatus());
        assertEquals("Done", summary.finalResponse());
        assertEquals(4, summary.totalEvents());
        assertEquals(1, summary.toolCallCount());
        assertEquals("Bash", summary.lastToolName());
        assertTrue(summary.lastStageSummary().contains("SUCCESS"));
    }

    @Test
    @DisplayName(
            "DefaultClaudeCodeProcessRunner should enforce idle timeout with SIGTERM and preserve"
                    + " session_id")
    void testIdleTimeoutWithGracefulSigtermAndSessionCapture(@TempDir Path tempDir)
            throws Exception {
        Path fakeClaude = tempDir.resolve("fake-claude-idle.sh");
        Files.writeString(
                fakeClaude,
                "#!/bin/sh\n"
                    + "echo '{\"type\":\"system\",\"subtype\":\"init\",\"session_id\":\"claude-idle-777\"}'\n"
                    + "echo '{\"type\":\"assistant\",\"session_id\":\"claude-idle-777\",\"message\":{\"content\":[{\"type\":\"tool_use\",\"id\":\"t1\",\"name\":\"Bash\"}]}}'\n"
                    + "sleep 15\n");
        fakeClaude.toFile().setExecutable(true);

        AtomicReference<String> cachedEarly = new AtomicReference<>();
        DefaultClaudeCodeProcessRunner runner = new DefaultClaudeCodeProcessRunner(path -> path, 2);
        ClaudeCodeExecutionResult result =
                runner.execute(
                        new ClaudeCodeExecutionRequest(
                                fakeClaude.toString(),
                                "test",
                                tempDir,
                                null,
                                null,
                                null,
                                15,
                                1,
                                null,
                                false,
                                null,
                                cachedEarly::set));

        assertTrue(result.timedOut());
        assertFalse(result.success());
        assertEquals(ClaudeCodeTimeoutReason.IDLE_TIMEOUT, result.timeoutReason());
        assertEquals("claude-idle-777", cachedEarly.get());
        assertEquals("claude-idle-777", result.conversationId());
        assertTrue(result.lastStageSummary().contains("Bash"));
    }

    @Test
    @DisplayName(
            "DefaultClaudeCodeProcessRunner should reset idle timer on stream events and escalate"
                    + " to SIGKILL if SIGTERM is ignored")
    void testStreamHeartbeatResetsIdleAndHardTimeoutEscalatesToSigkill(@TempDir Path tempDir)
            throws Exception {
        Path fakeClaude = tempDir.resolve("fake-claude-hard.sh");
        Files.writeString(
                fakeClaude,
                "#!/bin/sh\n"
                    + "trap '' TERM\n"
                    + "echo '{\"type\":\"system\",\"subtype\":\"init\",\"session_id\":\"claude-hard-888\"}'\n"
                    + "i=0\n"
                    + "while [ $i -lt 20 ]; do\n"
                    + "  sleep 0.4\n"
                    + "  echo"
                    + " '{\"type\":\"stream_event\",\"session_id\":\"claude-hard-888\",\"event\":{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"chunk\"}}}'\n"
                    + "  i=$((i+1))\n"
                    + "done\n");
        fakeClaude.toFile().setExecutable(true);

        DefaultClaudeCodeProcessRunner runner = new DefaultClaudeCodeProcessRunner(path -> path, 1);
        ClaudeCodeExecutionResult result =
                runner.execute(
                        new ClaudeCodeExecutionRequest(
                                fakeClaude.toString(),
                                "test",
                                tempDir,
                                null,
                                null,
                                null,
                                3,
                                2,
                                null,
                                false,
                                null,
                                null));

        assertTrue(result.timedOut());
        assertFalse(result.success());
        assertEquals(ClaudeCodeTimeoutReason.HARD_TIMEOUT, result.timeoutReason());
        assertEquals("claude-hard-888", result.conversationId());
        assertNotNull(result.streamSummary());
        assertTrue(result.streamSummary().totalEvents() >= 2);
    }

    @Test
    @DisplayName("ClaudeCodeJsonUtils should extract session_id and conversation_id cleanly")
    void testExtractConversationId() {
        assertEquals(
                "sess-001",
                ClaudeCodeJsonUtils.extractConversationId(
                        "{\"type\":\"result\",\"session_id\":\"sess-001\",\"result\":\"ok\"}"));
        assertEquals(
                "sess-ndjson",
                ClaudeCodeJsonUtils.extractConversationId(
                        "{\"type\":\"system\",\"subtype\":\"init\",\"session_id\":\"sess-ndjson\"}\n"
                            + "{\"type\":\"assistant\"}"));
        assertEquals(
                "conv-002",
                ClaudeCodeJsonUtils.extractConversationId("{\"conversation_id\":\"conv-002\"}"));
        assertEquals(
                "sess-last",
                ClaudeCodeJsonUtils.extractConversationId(
                        "[{\"type\":\"init\"},{\"type\":\"result\",\"session_id\":\"sess-last\"}]"));
        assertNull(ClaudeCodeJsonUtils.extractConversationId("{\"status\":\"ok\"}"));
        assertNull(ClaudeCodeJsonUtils.extractConversationId("plain text"));
    }
}
