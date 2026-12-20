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
package ai.emailclaw.emailclaw.model;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Built-in role agent creation templates.
 *
 * <p>With dual-model Orchestrator Mode natively available on any agent (including {@code default}),
 * fresh installations start with a clean single {@code Default Agent}. The historical specialized
 * role agents ({@code planner}, {@code executor}, {@code reviewer}, {@code synthesizer}) are
 * provided here as opt-in creation wizard presets, while existing installations keep their
 * persisted {@code agents.json} entries intact.
 */
public final class AgentTemplateCatalog {

    /**
     * Immutable creation template describing a specialized preset agent.
     *
     * @param id default agent identifier
     * @param name display name
     * @param summaryLabel concise picker label shown in the Create Agent wizard
     * @param description pre-populated system role description
     * @param recommendedModelMode default {@link ModelExecutionMode} for agents created from this
     *     template
     */
    public record AgentTemplate(
            String id,
            String name,
            String summaryLabel,
            String description,
            ModelExecutionMode recommendedModelMode) {

        public AgentTemplate {
            Objects.requireNonNull(id, "id must not be null");
            Objects.requireNonNull(name, "name must not be null");
            summaryLabel = summaryLabel == null ? name : summaryLabel;
            description = description == null ? "" : description;
            recommendedModelMode =
                    recommendedModelMode == null
                            ? ModelExecutionMode.INHERIT
                            : recommendedModelMode;
        }

        /**
         * Instantiates a mutable {@link AgentInfo} pre-populated from this template.
         *
         * @param availableSkills optional skill names to enable by default
         * @param workspaceRoot optional workspace root directory for computing workspacePath
         * @return pre-populated {@link AgentInfo}
         */
        public AgentInfo toAgentInfo(List<String> availableSkills, Path workspaceRoot) {
            AgentInfo agent = new AgentInfo();
            agent.setId(id);
            agent.setName(name);
            agent.setDescription(description);
            agent.setEnabled(true);
            agent.setModelMode(recommendedModelMode);
            if (workspaceRoot != null) {
                agent.setWorkspacePath(workspaceRoot.resolve(id).toString());
            }
            if (availableSkills != null && !availableSkills.isEmpty()) {
                agent.getSkillNames().addAll(availableSkills);
            }
            return agent;
        }
    }

    private static final List<AgentTemplate> BUILTIN_TEMPLATES =
            List.of(
                    new AgentTemplate(
                            AgentIds.PLANNER,
                            "Planner",
                            "Planner — Task Breakdown & Orchestration",
                            "The brain of the system. Receives raw fuzzy instructions from users,"
                                    + " breaks them down into ordered sub-tasks, and decides which"
                                    + " specific Agent to dispatch the tasks to.",
                            ModelExecutionMode.ORCHESTRATOR),
                    new AgentTemplate(
                            AgentIds.EXECUTOR,
                            "Executor",
                            "Executor — Tool & Action Execution Specialist",
                            "The hands and feet of the system. Responsible for executing specific"
                                    + " actions. It can call external tools (such as search engine"
                                    + " API, execute local scripts, query databases) to obtain real"
                                    + " data or complete specific calculations.",
                            ModelExecutionMode.SINGLE),
                    new AgentTemplate(
                            AgentIds.REVIEWER,
                            "Reviewer",
                            "Reviewer — Quality & Code Verification Inspector",
                            "The system's quality inspector. Receives output from the executor and"
                                    + " checks it based on specific standards (such as code specs,"
                                    + " factual accuracy, logical coherence). If it does not meet"
                                    + " the standards, it will return the task to the executor for"
                                    + " a retry.",
                            ModelExecutionMode.INHERIT),
                    new AgentTemplate(
                            AgentIds.SYNTHESIZER,
                            "Synthesizer",
                            "Synthesizer — Report Integration & Formatting",
                            "The system's external window. Collects fragmented results and review"
                                    + " comments from all previous links, integrates, typesets, and"
                                    + " converts them into a final response that meets the user's"
                                    + " expected format.",
                            ModelExecutionMode.INHERIT));

    private AgentTemplateCatalog() {}

    /** Returns the immutable list of built-in agent creation templates. */
    public static List<AgentTemplate> builtInTemplates() {
        return BUILTIN_TEMPLATES;
    }

    /** Looks up a built-in template by its ID (case-insensitive). */
    public static Optional<AgentTemplate> findById(String templateId) {
        if (templateId == null || templateId.isBlank()) {
            return Optional.empty();
        }
        String trimmed = templateId.trim();
        return BUILTIN_TEMPLATES.stream().filter(t -> t.id().equalsIgnoreCase(trimmed)).findFirst();
    }
}
