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
package ai.emailclaw.emailclaw.ui;

import ai.emailclaw.emailclaw.model.TokenUsageRecord;
import ai.emailclaw.emailclaw.service.orchestrator.ModelAttributionMiddleware;
import ai.emailclaw.emailclaw.storage.AppContext;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Logger;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.chart.CategoryAxis;
import javafx.scene.chart.LineChart;
import javafx.scene.chart.NumberAxis;
import javafx.scene.chart.XYChart;
import javafx.scene.control.Button;
import javafx.scene.control.DatePicker;
import javafx.scene.control.Label;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;

public class TokenUsageView implements ViewPane {
    /**
     * Token usage view.
     */
    private static final Logger LOGGER = Logger.getLogger(TokenUsageView.class.getName());

    /** Conservative flagship-to-executor token price ratio used for estimated cost savings. */
    private static final double ESTIMATED_COST_RATIO_SAVINGS_FACTOR = 0.80;

    /**
     * Immutable aggregated Orchestrator vs Executor efficiency summary for a set of token usage
     * records.
     */
    public record OrchestratorUsageSummary(
            long orchestratorTokens,
            long executorTokens,
            long explorerTokens,
            long singleTokens,
            double orchestratorSharePercent,
            double executorOffloadPercent,
            double estimatedCostSavingsPercent) {

        public long dualModelTotalTokens() {
            return orchestratorTokens + executorTokens + explorerTokens;
        }

        public long workerTokens() {
            return executorTokens + explorerTokens;
        }

        public boolean hasDualModelUsage() {
            return dualModelTotalTokens() > 0;
        }
    }

    private final AppContext repository;
    private final BorderPane root = new BorderPane();
    private final DatePicker from = new DatePicker(LocalDate.now().minusDays(30));
    private final DatePicker to = new DatePicker(LocalDate.now());
    private final Label result = new Label();
    private final Label orchestratorEfficiencyTitle =
            new Label("Orchestrator Efficiency & Token Offload");
    private final Label orchestratorEfficiencyMetrics = new Label();
    private final Label orchestratorEfficiencyNote = new Label();
    private final VBox orchestratorSummaryCard = new VBox(4);
    private final LineChart<String, Number> byModelChart =
            new LineChart<>(new CategoryAxis(), new NumberAxis());
    private final LineChart<String, Number> byTypeChart =
            new LineChart<>(new CategoryAxis(), new NumberAxis());

    public TokenUsageView(AppContext repository) {
        this.repository = repository;
        buildUi();
        refresh();
    }

    /**
     * Computes Orchestrator vs Executor/Explorer token offload and conservative estimated flagship
     * cost savings across the given records.
     */
    public static OrchestratorUsageSummary summarizeOrchestratorUsage(
            List<TokenUsageRecord> records) {
        long orchTokens = 0;
        long execTokens = 0;
        long expTokens = 0;
        long singleTokens = 0;
        if (records != null) {
            for (TokenUsageRecord r : records) {
                if (r == null) {
                    continue;
                }
                long total = Math.max(0L, r.promptTokens()) + Math.max(0L, r.completionTokens());
                String role =
                        r.modelRole() == null
                                ? TokenUsageRecord.DEFAULT_ROLE
                                : r.modelRole().trim().toLowerCase(Locale.ROOT);
                switch (role) {
                    case ModelAttributionMiddleware.ROLE_ORCHESTRATOR -> orchTokens += total;
                    case ModelAttributionMiddleware.ROLE_EXECUTOR -> execTokens += total;
                    case ModelAttributionMiddleware.ROLE_EXPLORER -> expTokens += total;
                    default -> singleTokens += total;
                }
            }
        }
        long dualTotal = orchTokens + execTokens + expTokens;
        long workerTotal = execTokens + expTokens;
        double orchShare = dualTotal > 0 ? (orchTokens * 100.0 / dualTotal) : 0.0;
        double offloadPct = dualTotal > 0 ? (workerTotal * 100.0 / dualTotal) : 0.0;
        double estSavings = offloadPct * ESTIMATED_COST_RATIO_SAVINGS_FACTOR;
        return new OrchestratorUsageSummary(
                orchTokens, execTokens, expTokens, singleTokens, orchShare, offloadPct, estSavings);
    }

    private void buildUi() {
        VBox page = new VBox(10);
        page.getStyleClass().add("page");
        page.setPadding(new Insets(14));
        Label title = new Label("Settings  /  Token Usage");
        title.getStyleClass().add("page-title");
        Button refresh = new Button("Refresh");
        refresh.getStyleClass().add("primary-btn");
        refresh.setOnAction(e -> refresh());
        HBox filters = new HBox(8, from, to, refresh);
        filters.setAlignment(Pos.CENTER_LEFT);
        result.getStyleClass().add("muted");

        orchestratorSummaryCard.getStyleClass().add("card-lite");
        orchestratorSummaryCard.setPadding(new Insets(10, 12, 10, 12));
        orchestratorEfficiencyTitle.getStyleClass().add("fw-bold-14");
        orchestratorEfficiencyMetrics.setWrapText(true);
        orchestratorEfficiencyNote.getStyleClass().add("muted");
        orchestratorEfficiencyNote.setWrapText(true);
        orchestratorSummaryCard
                .getChildren()
                .addAll(
                        orchestratorEfficiencyTitle,
                        orchestratorEfficiencyMetrics,
                        orchestratorEfficiencyNote);

        byModelChart.setTitle("Token Trend by Model & Role");
        byModelChart.setCreateSymbols(false);
        byTypeChart.setTitle("Token Trend by Token Type");
        byTypeChart.setCreateSymbols(false);
        page.getChildren()
                .addAll(title, filters, result, orchestratorSummaryCard, byModelChart, byTypeChart);
        root.setCenter(page);
    }

    @Override
    public Node root() {
        return root;
    }

    @Override
    public void refresh() {
        LOGGER.fine("Refresh token usage statistics");
        LocalDate start = from.getValue();
        LocalDate end = to.getValue();
        List<TokenUsageRecord> records =
                repository.loadTokenUsage().stream()
                        .filter(
                                r -> {
                                    LocalDate d = LocalDate.parse(r.date());
                                    return (d.isEqual(start) || d.isAfter(start))
                                            && (d.isEqual(end) || d.isBefore(end));
                                })
                        .toList();
        if (records.isEmpty()) {
            result.setText("No token usage data in the selected period");
            orchestratorEfficiencyMetrics.setText(
                    "No Orchestrator dual-model runs recorded in this period.");
            orchestratorEfficiencyNote.setText(
                    "Enable Orchestrator Mode in Settings / Models or the Chat model menu to track"
                            + " Planner vs Executor offload.");
            byModelChart.getData().clear();
            byTypeChart.getData().clear();
            return;
        }
        long prompt = records.stream().mapToLong(TokenUsageRecord::promptTokens).sum();
        long completion = records.stream().mapToLong(TokenUsageRecord::completionTokens).sum();
        long cached = records.stream().mapToLong(TokenUsageRecord::cachedTokens).sum();
        result.setText(
                "Records: "
                        + records.size()
                        + " | Prompt Tokens: "
                        + prompt
                        + " | Completion Tokens: "
                        + completion
                        + " | Cached: "
                        + cached
                        + " | Total: "
                        + (prompt + completion));

        OrchestratorUsageSummary summary = summarizeOrchestratorUsage(records);
        if (summary.hasDualModelUsage()) {
            orchestratorEfficiencyMetrics.setText(
                    String.format(
                            Locale.ROOT,
                            "Orchestrator: %,d (%.1f%%)  |  Executor + Explorer: %,d (%.1f%%)"
                                    + "  |  Single-Model: %,d  |  Est. Flagship Cost Saved:"
                                    + " ~%.1f%%",
                            summary.orchestratorTokens(),
                            summary.orchestratorSharePercent(),
                            summary.workerTokens(),
                            summary.executorOffloadPercent(),
                            summary.singleTokens(),
                            summary.estimatedCostSavingsPercent()));
            orchestratorEfficiencyNote.setText(
                    String.format(
                            Locale.ROOT,
                            "Breakdown: Executor=%,d, Explorer=%,d. Savings estimate assumes a"
                                    + " conservative 5x price ratio between flagship Orchestrator"
                                    + " and fast Executor models.",
                            summary.executorTokens(),
                            summary.explorerTokens()));
        } else {
            orchestratorEfficiencyMetrics.setText(
                    String.format(
                            Locale.ROOT,
                            "Single-Model Only: %,d tokens (0%% offloaded to Executor)",
                            summary.singleTokens()));
            orchestratorEfficiencyNote.setText(
                    "Switch to Orchestrator Mode to offload heavy execution loops and background"
                            + " tasks to a faster, cheaper Executor Model.");
        }

        Map<String, Map<String, Long>> dailyModel = new LinkedHashMap<>();
        Map<String, Long> dailyPrompt = new LinkedHashMap<>();
        Map<String, Long> dailyCompletion = new LinkedHashMap<>();
        for (TokenUsageRecord r : records) {
            String baseModel =
                    (r.modelId() == null || r.modelId().isBlank()) ? "(unknown)" : r.modelId();
            String role = r.modelRole();
            String seriesKey =
                    (role != null
                                    && !role.isBlank()
                                    && !TokenUsageRecord.DEFAULT_ROLE.equalsIgnoreCase(role))
                            ? baseModel + " [" + role + "]"
                            : baseModel;
            dailyModel.computeIfAbsent(seriesKey, ignored -> new LinkedHashMap<>());
            Map<String, Long> one = dailyModel.get(seriesKey);
            one.put(
                    r.date(),
                    one.getOrDefault(r.date(), 0L) + r.promptTokens() + r.completionTokens());
            dailyPrompt.put(r.date(), dailyPrompt.getOrDefault(r.date(), 0L) + r.promptTokens());
            dailyCompletion.put(
                    r.date(), dailyCompletion.getOrDefault(r.date(), 0L) + r.completionTokens());
        }

        byModelChart.getData().clear();
        for (Map.Entry<String, Map<String, Long>> e : dailyModel.entrySet()) {
            XYChart.Series<String, Number> s = new XYChart.Series<>();
            s.setName(e.getKey());
            e.getValue().entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(x -> s.getData().add(new XYChart.Data<>(x.getKey(), x.getValue())));
            byModelChart.getData().add(s);
        }

        byTypeChart.getData().clear();
        XYChart.Series<String, Number> promptSeries = new XYChart.Series<>();
        promptSeries.setName("prompt_tokens");
        dailyPrompt.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(
                        x ->
                                promptSeries
                                        .getData()
                                        .add(new XYChart.Data<>(x.getKey(), x.getValue())));
        XYChart.Series<String, Number> completionSeries = new XYChart.Series<>();
        completionSeries.setName("completion_tokens");
        dailyCompletion.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(
                        x ->
                                completionSeries
                                        .getData()
                                        .add(new XYChart.Data<>(x.getKey(), x.getValue())));
        XYChart.Series<String, Number> totalSeries = new XYChart.Series<>();
        totalSeries.setName("total_tokens");
        for (Map.Entry<String, Long> p : dailyPrompt.entrySet()) {
            long c = dailyCompletion.getOrDefault(p.getKey(), 0L);
            totalSeries.getData().add(new XYChart.Data<>(p.getKey(), p.getValue() + c));
        }
        byTypeChart.getData().addAll(promptSeries, completionSeries, totalSeries);
    }
}
