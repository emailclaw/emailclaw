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
package ai.emailclaw.emailclaw.plugin.tool.codex;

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
 * Unit tests for {@link InvokeCodexCliTool} and {@link InvokeCodexCliPlugin}.
 */
class InvokeCodexCliToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName(
            "Tool invocation should pass prompt, model, sandbox flags, and working directory,"
                    + " returning ToolResultBlock")
    void testToolExecutionSuccess() throws Exception {
        AtomicReference<CodexExecutionRequest> capturedRequest = new AtomicReference<>();

        CodexProcessRunner mockRunner =
                request -> {
                    capturedRequest.set(request);
                    return new CodexExecutionResult(
                            0,
                            "{\"type\":\"thread.started\",\"thread_id\":\"019a-thread-1\"}\n"
                                    + "{\"type\":\"item.completed\",\"status\":\"completed\","
                                    + "\"modifiedFiles\":[\"App.java\"]}",
                            "",
                            false,
                            true,
                            null);
                };

        InvokeCodexCliTool tool = new InvokeCodexCliTool(null, mockRunner, "codex", 120);

        ToolResultBlock resultBlock =
                tool.invokeCodexCli(
                        "Refactor App.java to improve logging",
                        null,
                        "gpt-5",
                        "High",
                        "workspace-write",
                        60,
                        null,
                        true,
                        null);

        assertNotNull(resultBlock);
        assertEquals(ToolResultState.SUCCESS, resultBlock.getState());
        CodexExecutionRequest req = capturedRequest.get();
        assertNotNull(req);
        assertEquals("codex", req.cliPath());
        assertEquals("Refactor App.java to improve logging", req.prompt());
        assertNotNull(req.workingDirectory());
        assertEquals("gpt-5", req.model());
        assertEquals("high", req.effort());
        assertEquals("workspace-write", req.sandbox());
        assertEquals(60, req.hardTimeoutSeconds());
        assertTrue(req.continueLastSession());
        assertNull(req.conversation());
        assertEquals(0, resultBlock.getMetadata().get("exitCode"));
        assertEquals(false, resultBlock.getMetadata().get("timedOut"));
        assertEquals("019a-thread-1", resultBlock.getMetadata().get("conversationId"));

        assertFalse(resultBlock.getOutput().isEmpty());
        String outputText = ((TextBlock) resultBlock.getOutput().get(0)).getText();
        JsonNode node = MAPPER.readTree(outputText);
        assertTrue(node.isArray());
        assertEquals("019a-thread-1", node.get(0).get("thread_id").asString());
        assertEquals("completed", node.get(1).get("status").asString());
        assertEquals("App.java", node.get(1).get("modifiedFiles").get(0).asString());

        // Default continue_last_session (null -> false) for strict session isolation
        tool.invokeCodexCli(
                "Refactor App.java to improve logging",
                null,
                "  ",
                "  ",
                "workspace-write",
                60,
                null,
                null,
                null);
        assertFalse(capturedRequest.get().continueLastSession());
        assertNull(capturedRequest.get().model());
        assertNull(capturedRequest.get().effort());
        assertNull(capturedRequest.get().conversation());

        // Explicit conversation ID overrides continue_last_session (never passes --last)
        tool.invokeCodexCli(
                "Continue thread",
                null,
                "gpt-5",
                "XHIGH",
                "workspace-write",
                60,
                null,
                true,
                "  019a-thread-1  ");
        assertFalse(capturedRequest.get().continueLastSession());
        assertEquals("019a-thread-1", capturedRequest.get().conversation());
        assertEquals("xhigh", capturedRequest.get().effort());
    }

    @Test
    @DisplayName(
            "Tool invocation should handle timeout gracefully with resumable thread_id and stage"
                    + " summary")
    void testToolTimeoutHandling() throws Exception {
        CodexStreamSummary summary =
                new CodexStreamSummary(
                        "019a-timeout-42",
                        null,
                        null,
                        null,
                        null,
                        "Partial Codex output",
                        "item.started",
                        "command_execution",
                        "started",
                        "mvn test",
                        1,
                        3,
                        1,
                        "Item [command_execution:mvn test] started");
        CodexProcessRunner timeoutRunner =
                request -> {
                    if (request.onConversationIdDiscovered() != null) {
                        request.onConversationIdDiscovered().accept("019a-timeout-42");
                    }
                    return new CodexExecutionResult(
                            -1,
                            "",
                            "Process killed due to timeout",
                            true,
                            false,
                            "Codex CLI execution timed out after "
                                    + request.hardTimeoutSeconds()
                                    + " seconds.",
                            CodexTimeoutReason.HARD_TIMEOUT,
                            "019a-timeout-42",
                            "Item [command_execution:mvn test] started",
                            summary);
                };

        InvokeCodexCliTool tool = new InvokeCodexCliTool(null, timeoutRunner, "codex", 10);
        ToolResultBlock errorBlock =
                tool.invokeCodexCli(
                        "Long running codex task", null, null, null, null, 10, null, null, null);

        assertNotNull(errorBlock);
        assertEquals(ToolResultState.ERROR, errorBlock.getState());
        assertEquals(true, errorBlock.getMetadata().get("timedOut"));
        assertEquals("HARD_TIMEOUT", errorBlock.getMetadata().get("timeoutReason"));
        assertEquals(true, errorBlock.getMetadata().get("resumable"));
        assertEquals("019a-timeout-42", errorBlock.getMetadata().get("conversationId"));
        assertEquals(
                "Item [command_execution:mvn test] started",
                errorBlock.getMetadata().get("lastStageSummary"));
        assertEquals(-1, errorBlock.getMetadata().get("exitCode"));

        String outputText = ((TextBlock) errorBlock.getOutput().get(0)).getText();
        JsonNode node = MAPPER.readTree(outputText);
        assertFalse(node.get("success").asBoolean());
        assertTrue(node.get("timedOut").asBoolean());
        assertTrue(node.get("resumable").asBoolean());
        assertEquals("019a-timeout-42", node.get("conversation_id").asString());
        assertTrue(node.get("error").asString().contains("timed out"));
        assertEquals(-1, node.get("exitCode").asInt());
    }

    @Test
    @DisplayName("Tool should reject empty prompts immediately with error ToolResultBlock")
    void testEmptyPromptHandling() throws Exception {
        InvokeCodexCliTool tool = new InvokeCodexCliTool(null);
        ToolResultBlock errorBlock =
                tool.invokeCodexCli("   ", null, null, null, null, null, null, false, null);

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
        InvokeCodexCliTool tool = new InvokeCodexCliTool(null);
        ToolResultBlock errorBlock =
                tool.invokeCodexCli(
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
        InvokeCodexCliPlugin plugin = new InvokeCodexCliPlugin();
        PluginRegistry registry = new PluginRegistry();

        assertEquals("emailclaw-plugin-tool-invokeCodexCli", plugin.id());
        assertEquals("Invoke Codex CLI", plugin.displayName());
        assertEquals("invokeCodexCli", plugin.getToolName());

        plugin.register(registry);
        assertTrue(
                registry.getTools().containsKey("invokeCodexCli"),
                "Registry must contain invokeCodexCli tool");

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
        assertEquals(plain, CodexJsonUtils.extractCleanJson(plain));

        // Markdown JSON
        String md = "```json\n{\"answer\": 42}\n```";
        assertEquals("{\"answer\": 42}", CodexJsonUtils.extractCleanJson(md));

        // Markdown without json tag
        String mdRaw = "```\n{\"foo\": \"bar\"}\n```";
        assertEquals("{\"foo\": \"bar\"}", CodexJsonUtils.extractCleanJson(mdRaw));

        // NDJSON (JSON Lines)
        String ndjson = "{\"type\":\"turn_start\"}\n{\"type\":\"turn_end\"}";
        String ndjsonResult = CodexJsonUtils.extractCleanJson(ndjson);
        JsonNode ndjsonNode = MAPPER.readTree(ndjsonResult);
        assertTrue(ndjsonNode.isArray());
        assertEquals(2, ndjsonNode.size());

        // Mixed text surrounding JSON object
        String surrounded = "Output:\n{\"result\":123}\nDone";
        assertEquals("{\"result\":123}", CodexJsonUtils.extractCleanJson(surrounded));

        // Plain raw text fallback
        String raw = "Plain text output from codex";
        String rawJson = CodexJsonUtils.extractCleanJson(raw);
        JsonNode rawNode = MAPPER.readTree(rawJson);
        assertTrue(rawNode.get("success").asBoolean());
        assertEquals("Plain text output from codex", rawNode.get("rawOutput").asString());
    }

    @Test
    @DisplayName(
            "Tool invocation should isolate new sessions by default, auto-resume within the same"
                    + " Emailclaw session, and honor explicit --last / new_session overrides")
    void testSessionIsolationAndResumptionRules() {
        AtomicReference<CodexExecutionRequest> captured = new AtomicReference<>();
        AtomicInteger callSeq = new AtomicInteger(0);
        CodexProcessRunner mockRunner =
                request -> {
                    captured.set(request);
                    int seq = callSeq.incrementAndGet();
                    String threadId = "019a-thread-seq-" + seq;
                    if (request.onConversationIdDiscovered() != null) {
                        request.onConversationIdDiscovered().accept(threadId);
                    }
                    return new CodexExecutionResult(
                            0,
                            "{\"type\":\"thread.started\",\"thread_id\":\"" + threadId + "\"}",
                            "",
                            false,
                            true,
                            null,
                            CodexTimeoutReason.NONE,
                            threadId,
                            "Turn completed",
                            null);
                };

        InvokeCodexCliTool tool =
                new InvokeCodexCliTool(
                        null, mockRunner, "codex", 1800, 180, new CodexSessionCache());

        ProjectInfo projectA = new ProjectInfo();
        projectA.setId("proj-a");
        RuntimeContext sessionA1 =
                RuntimeContext.builder()
                        .sessionId("sess-1")
                        .put(ProjectInfo.class, projectA)
                        .build();

        // 1. First call in new Emailclaw session -> strict isolation
        tool.invokeCodexCli(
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

        // 2. Second call in same proj-a/sess-1 -> auto-resumes cached 019a-thread-seq-1
        tool.invokeCodexCli(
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
        assertEquals("019a-thread-seq-1", captured.get().conversation());

        // 3. Different session in same project -> isolated fresh thread
        RuntimeContext sessionA2 =
                RuntimeContext.builder()
                        .sessionId("sess-2")
                        .put(ProjectInfo.class, projectA)
                        .build();
        tool.invokeCodexCli(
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

        // 4. Different project with same sessionId -> isolated fresh thread
        ProjectInfo projectB = new ProjectInfo();
        projectB.setId("proj-b");
        RuntimeContext sessionB1 =
                RuntimeContext.builder()
                        .sessionId("sess-1")
                        .put(ProjectInfo.class, projectB)
                        .build();
        tool.invokeCodexCli(
                sessionB1,
                "First prompt in proj-b/sess-1",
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

        // 5. Explicit new_session=true resets cache and forces fresh thread
        tool.invokeCodexCli(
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

        // 6. Explicit continue_last_session=true passes resume --last
        tool.invokeCodexCli(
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
        AtomicReference<CodexExecutionRequest> captured = new AtomicReference<>();
        CodexProcessRunner mockRunner =
                request -> {
                    captured.set(request);
                    return new CodexExecutionResult(
                            0, "{\"type\":\"turn.completed\"}", "", false, true, null);
                };

        InvokeCodexCliTool tool =
                new InvokeCodexCliTool(
                        null, mockRunner, "codex", 1800, 180, new CodexSessionCache());

        AgentConfiguration config = new AgentConfiguration();
        config.setTaskExecutionTimeoutSeconds(1200);
        RuntimeContext runtimeContext =
                RuntimeContext.builder()
                        .sessionId("sess-timeout")
                        .put(AgentConfiguration.class, config)
                        .build();

        tool.invokeCodexCli(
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
    @DisplayName("CodexStreamEventParser should capture thread_id immediately and track items")
    void testStreamEventParser() {
        AtomicReference<String> immediateId = new AtomicReference<>();
        CodexStreamEventParser parser = new CodexStreamEventParser(immediateId::set);

        assertFalse(parser.acceptLine("  "));
        assertTrue(
                parser.acceptLine(
                        "{\"type\":\"thread.started\",\"thread_id\":\"019a-stream-99\"}"));
        assertEquals("019a-stream-99", immediateId.get());

        assertTrue(parser.acceptLine("{\"type\":\"turn.started\"}"));
        assertTrue(
                parser.acceptLine(
                        "{\"type\":\"item.started\",\"item\":{\"id\":\"item_1\",\"type\":\"command_execution\",\"command\":\"mvn"
                            + " test\",\"status\":\"in_progress\"}}"));
        assertTrue(
                parser.acceptLine(
                        "{\"type\":\"item.completed\",\"item\":{\"id\":\"item_2\",\"type\":\"agent_message\",\"text\":\"All"
                            + " good\"}}"));
        assertTrue(
                parser.acceptLine(
                        "{\"type\":\"turn.completed\",\"usage\":{\"input_tokens\":100,\"output_tokens\":20}}"));

        CodexStreamSummary summary = parser.snapshot();
        assertEquals("019a-stream-99", summary.conversationId());
        assertEquals("SUCCESS", summary.terminalStatus());
        assertEquals("All good", summary.finalResponse());
        assertEquals(5, summary.totalEvents());
        assertEquals(1, summary.toolCallCount());
        assertEquals("mvn test", summary.lastToolName());
        assertTrue(summary.lastStageSummary().contains("completed"));
    }

    @Test
    @DisplayName(
            "DefaultCodexProcessRunner should enforce idle timeout with SIGTERM and preserve"
                    + " thread_id")
    void testIdleTimeoutWithGracefulSigtermAndThreadCapture(@TempDir Path tempDir)
            throws Exception {
        Path fakeCodex = tempDir.resolve("fake-codex-idle.sh");
        Files.writeString(
                fakeCodex,
                "#!/bin/sh\n"
                    + "echo '{\"type\":\"thread.started\",\"thread_id\":\"019a-idle-777\"}'\n"
                    + "echo '{\"type\":\"item.started\",\"item\":{\"id\":\"item_1\",\"type\":\"command_execution\",\"command\":\"sleep\",\"status\":\"in_progress\"}}'\n"
                    + "sleep 15\n");
        fakeCodex.toFile().setExecutable(true);

        AtomicReference<String> cachedEarly = new AtomicReference<>();
        DefaultCodexProcessRunner runner = new DefaultCodexProcessRunner(path -> path, 2);
        CodexExecutionResult result =
                runner.execute(
                        new CodexExecutionRequest(
                                fakeCodex.toString(),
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
        assertEquals(CodexTimeoutReason.IDLE_TIMEOUT, result.timeoutReason());
        assertEquals("019a-idle-777", cachedEarly.get());
        assertEquals("019a-idle-777", result.conversationId());
        assertTrue(result.lastStageSummary().contains("command_execution"));
    }

    @Test
    @DisplayName(
            "DefaultCodexProcessRunner should reset idle timer on JSONL events and escalate to"
                    + " SIGKILL if SIGTERM is ignored")
    void testStreamHeartbeatResetsIdleAndHardTimeoutEscalatesToSigkill(@TempDir Path tempDir)
            throws Exception {
        Path fakeCodex = tempDir.resolve("fake-codex-hard.sh");
        Files.writeString(
                fakeCodex,
                "#!/bin/sh\n"
                    + "trap '' TERM\n"
                    + "echo '{\"type\":\"thread.started\",\"thread_id\":\"019a-hard-888\"}'\n"
                    + "i=0\n"
                    + "while [ $i -lt 20 ]; do\n"
                    + "  sleep 0.4\n"
                    + "  echo"
                    + " \"{\\\"type\\\":\\\"item.updated\\\",\\\"item\\\":{\\\"id\\\":\\\"m1\\\",\\\"type\\\":\\\"agent_message\\\",\\\"delta\\\":\\\"chunk\\\"}}\"\n"
                    + "  i=$((i+1))\n"
                    + "done\n");
        fakeCodex.toFile().setExecutable(true);

        DefaultCodexProcessRunner runner = new DefaultCodexProcessRunner(path -> path, 1);
        CodexExecutionResult result =
                runner.execute(
                        new CodexExecutionRequest(
                                fakeCodex.toString(),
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
        assertEquals(CodexTimeoutReason.HARD_TIMEOUT, result.timeoutReason());
        assertEquals("019a-hard-888", result.conversationId());
        assertNotNull(result.streamSummary());
        assertTrue(result.streamSummary().totalEvents() >= 2);
    }

    @Test
    @DisplayName(
            "DefaultCodexProcessRunner buildCommand should correctly construct codex exec CLI"
                    + " arguments including conversation, model, effort, and --json")
    void testDefaultCodexProcessRunnerBuildCommand() {
        CodexPathResolver mockPathResolver = configuredPath -> "/resolved/bin/" + configuredPath;
        DefaultCodexProcessRunner runner = new DefaultCodexProcessRunner(mockPathResolver);

        // 1. New session without model, effort, or sandbox (no resume, no --last, no session id)
        List<String> cmd1 =
                runner.buildCommand("codex", "fix bug", null, null, null, null, false, null);
        assertEquals(
                List.of(
                        "/resolved/bin/codex",
                        "exec",
                        "--skip-git-repo-check",
                        "--json",
                        "fix bug"),
                cmd1);

        // 2. New session with model, effort, and sandbox
        List<String> cmd2 =
                runner.buildCommand(
                        "codex",
                        "add feature",
                        "gpt-5",
                        "high",
                        "workspace-write",
                        null,
                        false,
                        null);
        assertEquals(
                List.of(
                        "/resolved/bin/codex",
                        "exec",
                        "--skip-git-repo-check",
                        "--json",
                        "-m",
                        "gpt-5",
                        "-c",
                        "model_reasoning_effort=\"high\"",
                        "-s",
                        "workspace-write",
                        "add feature"),
                cmd2);

        // 3. Extra arguments specified with --json already present (deduplicated)
        List<String> cmd3 =
                runner.buildCommand(
                        "codex",
                        "review code",
                        null,
                        null,
                        null,
                        "--ephemeral --json",
                        false,
                        null);
        assertEquals(
                List.of(
                        "/resolved/bin/codex",
                        "exec",
                        "--skip-git-repo-check",
                        "--ephemeral",
                        "--json",
                        "review code"),
                cmd3);

        // 4. continueLastSession = true without conversation ID (default resume --last)
        // -s / --sandbox is omitted because 'codex exec resume' rejects -s.
        List<String> cmd4 =
                runner.buildCommand(
                        "codex",
                        "continue task",
                        "gpt-5",
                        "medium",
                        "workspace-write",
                        null,
                        true,
                        null);
        assertEquals(
                List.of(
                        "/resolved/bin/codex",
                        "exec",
                        "resume",
                        "--last",
                        "--skip-git-repo-check",
                        "--json",
                        "-m",
                        "gpt-5",
                        "-c",
                        "model_reasoning_effort=\"medium\"",
                        "continue task"),
                cmd4);

        // 5. Explicit conversation ID resumes that exact thread without --last or -s
        List<String> cmd5 =
                runner.buildCommand(
                        "codex",
                        "follow up",
                        "gpt-5",
                        "xhigh",
                        "workspace-write",
                        null,
                        true,
                        "019a-thread-42");
        assertEquals(
                List.of(
                        "/resolved/bin/codex",
                        "exec",
                        "resume",
                        "--skip-git-repo-check",
                        "--json",
                        "-m",
                        "gpt-5",
                        "-c",
                        "model_reasoning_effort=\"xhigh\"",
                        "019a-thread-42",
                        "follow up"),
                cmd5);

        // 6. Explicit conversation ID strips conflicting --last from extra_args and deduplicates
        // -m / model_reasoning_effort
        List<String> cmd6 =
                runner.buildCommand(
                        "codex",
                        "follow up clean",
                        "gpt-5",
                        "high",
                        null,
                        "--last -m o3 -c model_reasoning_effort=\"low\"",
                        true,
                        "019a-thread-99");
        assertEquals(
                List.of(
                        "/resolved/bin/codex",
                        "exec",
                        "resume",
                        "--skip-git-repo-check",
                        "--json",
                        "-m",
                        "o3",
                        "-c",
                        "model_reasoning_effort=\"low\"",
                        "019a-thread-99",
                        "follow up clean"),
                cmd6);
    }

    @Test
    @DisplayName("CodexJsonUtils should extract thread_id, conversation_id, and session_id")
    void testExtractConversationId() {
        assertEquals(
                "019a-abc",
                CodexJsonUtils.extractConversationId(
                        "[{\"type\":\"thread.started\",\"thread_id\":\"019a-abc\"},"
                                + "{\"type\":\"turn.completed\"}]"));
        assertEquals(
                "019a-ndjson",
                CodexJsonUtils.extractConversationId(
                        "{\"type\":\"thread.started\",\"thread_id\":\"019a-ndjson\"}\n"
                                + "{\"type\":\"turn.started\"}"));
        assertEquals(
                "conv-001",
                CodexJsonUtils.extractConversationId("{\"conversation_id\":\"conv-001\"}"));
        assertEquals(
                "sess-002", CodexJsonUtils.extractConversationId("{\"session_id\":\"sess-002\"}"));
        assertNull(CodexJsonUtils.extractConversationId("{\"status\":\"ok\"}"));
        assertNull(CodexJsonUtils.extractConversationId("plain text"));
    }

    @Test
    @DisplayName("DefaultCodexPathResolver should expand tildes and resolve paths")
    void testDefaultCodexPathResolver() {
        DefaultCodexPathResolver resolver = new DefaultCodexPathResolver();

        // 1. Tilde expansion
        String expanded = resolver.expandTilde("~/bin/codex");
        String userHome = System.getProperty("user.home");
        assertEquals(userHome + "/bin/codex", expanded);

        // 2. Fallback to command name when binary not found on path
        String resolvedNonExistent = resolver.resolveCliPath("nonexistent-codex-binary-12345");
        assertEquals("nonexistent-codex-binary-12345", resolvedNonExistent);

        // 3. Null or blank resolves to codex or discovered path
        String resolvedDefault = resolver.resolveCliPath(null);
        assertNotNull(resolvedDefault);
        assertFalse(resolvedDefault.isBlank());
    }
}
