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

import ai.emailclaw.emailclaw.service.memory.CuratedMemoryStore;
import ai.emailclaw.emailclaw.service.memory.DialecticUserModelingService;
import ai.emailclaw.emailclaw.service.memory.MemoryChangeAction;
import ai.emailclaw.emailclaw.service.memory.MemoryChangeProposal;
import ai.emailclaw.emailclaw.service.memory.MemoryChangeReviewService;
import ai.emailclaw.emailclaw.service.memory.MemoryChangeTier;
import ai.emailclaw.emailclaw.service.memory.MemoryDiffFormatter;
import ai.emailclaw.emailclaw.service.memory.MemoryService;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.SplitPane;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextArea;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.Window;

/**
 * Non-modal coalesced review dialog for Hermes long-term memory changes across Layer 2 Hot ({@code
 * MEMORY.md}), Layer 2 Warm ({@code memory_notes}), and Layer 3 User Model ({@code USER.md} /
 * {@code PROFILE.md}).
 */
public class MemoryChangeReviewDialog {

    private static final Logger LOGGER = Logger.getLogger(MemoryChangeReviewDialog.class.getName());
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private final MemoryChangeReviewService reviewService;
    private final Stage stage;
    private final Label pendingCountBadge = new Label();
    private final Label statusBanner = new Label();
    private final ListView<MemoryChangeProposal> proposalList = new ListView<>();
    private final Label metaLabel = new Label();
    private final Label rationaleLabel = new Label();
    private final VBox rationaleBox = new VBox(4);
    private final VBox diffLinesBox = new VBox(1);
    private final TextArea beforeArea = new TextArea();
    private final TextArea proposedArea = new TextArea();
    private final Label charCounterLabel = new Label();
    private final Button resetEditBtn = new Button("Reset Edit");
    private final CheckBox autoApproveBox =
            new CheckBox("Auto-approve future changes for this agent");
    private final Button rejectBtn = new Button("Reject");
    private final Button adoptBtn = new Button("Adopt");
    private final Button rejectAllBtn = new Button("Reject All");
    private final Button adoptSelectedBtn = new Button("Adopt Selected (0)");
    private final Button deferBtn = new Button("Defer");

    private final Map<String, Boolean> selectedIds = new LinkedHashMap<>();
    private final Map<String, String> editedDrafts = new HashMap<>();
    private String fallbackAgentId;
    private boolean updatingEditor = false;
    private boolean updatingAutoApprove = false;

    /**
     * Constructs a non-modal review stage owned by {@code owner}.
     *
     * @param owner parent desktop window
     * @param reviewService memory review orchestration service
     * @param fallbackAgentId default agent ID for the auto-approve checkbox when queue is empty
     */
    public MemoryChangeReviewDialog(
            Window owner, MemoryChangeReviewService reviewService, String fallbackAgentId) {
        this.reviewService =
                Objects.requireNonNull(reviewService, "reviewService must not be null");
        this.fallbackAgentId = fallbackAgentId;
        this.stage = new Stage();
        if (owner != null) {
            this.stage.initOwner(owner);
        }
        this.stage.initModality(Modality.NONE);
        this.stage.setTitle("Hermes Memory Change Review");
        this.stage.setMinWidth(920);
        this.stage.setMinHeight(620);

        BorderPane root = buildUi();
        Scene scene = new Scene(root, 1080, 680);
        var cssUrl = getClass().getResource("/ai/emailclaw/emailclaw/css/app.css");
        if (cssUrl != null) {
            scene.getStylesheets().add(cssUrl.toExternalForm());
        }
        this.stage.setScene(scene);
        refreshProposals();
    }

    /** Shows and brings the review window to front, refreshing queued proposals. */
    public void showAndFocus() {
        refreshProposals();
        if (!stage.isShowing()) {
            stage.show();
        }
        stage.toFront();
    }

    /** Returns {@code true} while the review window is visible on screen. */
    public boolean isShowing() {
        return stage.isShowing();
    }

    /** Closes the review window without resolving deferred proposals. */
    public void close() {
        stage.close();
    }

    /** Updates the fallback agent ID used when syncing the auto-approve checkbox. */
    public void setFallbackAgentId(String agentId) {
        this.fallbackAgentId = agentId;
        syncAutoApproveCheckbox(proposalList.getSelectionModel().getSelectedItem());
    }

    /** Reloads pending proposals from storage, preserving selection and local text edits. */
    public void refreshProposals() {
        List<MemoryChangeProposal> pending = reviewService.listPending();
        MemoryChangeProposal previouslySelected =
                proposalList.getSelectionModel().getSelectedItem();
        String prevId = previouslySelected != null ? previouslySelected.id() : null;

        Map<String, Boolean> updatedSelections = new LinkedHashMap<>();
        for (MemoryChangeProposal p : pending) {
            updatedSelections.put(p.id(), selectedIds.getOrDefault(p.id(), Boolean.TRUE));
        }
        selectedIds.clear();
        selectedIds.putAll(updatedSelections);
        editedDrafts.keySet().retainAll(selectedIds.keySet());

        proposalList.getItems().setAll(pending);
        pendingCountBadge.setText(pending.size() + " pending");
        updateAdoptSelectedButton();

        if (pending.isEmpty()) {
            clearInspector();
            if (stage.isShowing()) {
                stage.close();
            }
            return;
        }

        int selectIdx = 0;
        if (prevId != null) {
            for (int i = 0; i < pending.size(); i++) {
                if (prevId.equals(pending.get(i).id())) {
                    selectIdx = i;
                    break;
                }
            }
        }
        proposalList.getSelectionModel().select(selectIdx);
        renderInspector(pending.get(selectIdx));
    }

    private BorderPane buildUi() {
        BorderPane root = new BorderPane();
        root.getStyleClass().add("page");
        root.setPadding(new Insets(14));

        // Header
        VBox titleBlock = new VBox(2);
        HBox titleRow = new HBox(8);
        titleRow.setAlignment(Pos.CENTER_LEFT);
        Label title = new Label("Hermes Memory Change Review");
        title.getStyleClass().add("page-title");
        pendingCountBadge.getStyleClass().add("lifecycle-draft");
        titleRow.getChildren().addAll(title, pendingCountBadge);
        Label subtitle =
                new Label(
                        "Inspect, edit, adopt, or reject proposed long-term memory updates before"
                                + " they are committed.");
        subtitle.getStyleClass().add("muted");
        titleBlock.getChildren().addAll(titleRow, subtitle);

        statusBanner.getStyleClass().add("review-error-banner");
        statusBanner.setWrapText(true);
        statusBanner.setVisible(false);
        statusBanner.setManaged(false);
        VBox topBox = new VBox(8, titleBlock, statusBanner);
        topBox.setPadding(new Insets(0, 0, 10, 0));
        root.setTop(topBox);

        // Left list
        proposalList.setCellFactory(lv -> createProposalCell());
        proposalList
                .getSelectionModel()
                .selectedItemProperty()
                .addListener((obs, oldItem, newItem) -> renderInspector(newItem));
        VBox leftPane = new VBox(6, new Label("Pending Proposals"), proposalList);
        VBox.setVgrow(proposalList, Priority.ALWAYS);
        leftPane.setPadding(new Insets(0, 8, 0, 0));

        // Right inspector
        metaLabel.getStyleClass().add("telemetry-meta");
        metaLabel.setWrapText(true);

        rationaleLabel.setWrapText(true);
        rationaleLabel.getStyleClass().add("muted");
        Label rationaleTitle = new Label("Rationale");
        rationaleTitle.getStyleClass().add("fw-600");
        rationaleBox.getChildren().addAll(rationaleTitle, rationaleLabel);
        rationaleBox.setPadding(new Insets(6, 10, 6, 10));
        rationaleBox.setStyle(
                "-fx-background-color: #f8fafc; -fx-border-color: #e2e8f0;"
                        + " -fx-border-radius: 6; -fx-background-radius: 6;");

        // Tab 1: Unified Diff
        diffLinesBox.setFillWidth(true);
        ScrollPane diffScroll = new ScrollPane(diffLinesBox);
        diffScroll.setFitToWidth(true);
        diffScroll.getStyleClass().add("diff-pane");
        Tab diffTab = new Tab("Unified Diff", diffScroll);
        diffTab.setClosable(false);

        // Tab 2: Side-by-Side / Edit
        beforeArea.setEditable(false);
        beforeArea.setWrapText(true);
        beforeArea.setStyle("-fx-font-family: 'JetBrains Mono', 'Consolas', 'Monospaced';");
        proposedArea.setWrapText(true);
        proposedArea.setStyle("-fx-font-family: 'JetBrains Mono', 'Consolas', 'Monospaced';");
        proposedArea
                .textProperty()
                .addListener(
                        (obs, o, n) -> {
                            if (updatingEditor) {
                                return;
                            }
                            MemoryChangeProposal selected =
                                    proposalList.getSelectionModel().getSelectedItem();
                            if (selected != null) {
                                editedDrafts.put(selected.id(), n);
                                updateCharCounter(selected, n);
                                renderDiffLines(selected.beforeContent(), n);
                            }
                        });
        resetEditBtn.getStyleClass().add("chip-btn");
        resetEditBtn.setOnAction(
                e -> {
                    MemoryChangeProposal selected =
                            proposalList.getSelectionModel().getSelectedItem();
                    if (selected != null) {
                        editedDrafts.remove(selected.id());
                        updatingEditor = true;
                        proposedArea.setText(selected.afterContent());
                        updatingEditor = false;
                        updateCharCounter(selected, selected.afterContent());
                        renderDiffLines(selected.beforeContent(), selected.afterContent());
                    }
                });

        VBox beforeCol = new VBox(4, new Label("Before (Current)"), beforeArea);
        VBox.setVgrow(beforeArea, Priority.ALWAYS);
        HBox proposedHeader = new HBox(8, new Label("Proposed (Editable)"), charCounterLabel);
        Region propSpacer = new Region();
        HBox.setHgrow(propSpacer, Priority.ALWAYS);
        proposedHeader.setAlignment(Pos.CENTER_LEFT);
        proposedHeader.getChildren().addAll(propSpacer, resetEditBtn);
        VBox afterCol = new VBox(4, proposedHeader, proposedArea);
        VBox.setVgrow(proposedArea, Priority.ALWAYS);

        SplitPane editSplit = new SplitPane(beforeCol, afterCol);
        editSplit.setDividerPositions(0.5);
        Tab editTab = new Tab("Side-by-Side / Edit", editSplit);
        editTab.setClosable(false);

        TabPane tabs = new TabPane(diffTab, editTab);
        VBox.setVgrow(tabs, Priority.ALWAYS);

        VBox rightPane = new VBox(8, metaLabel, rationaleBox, tabs);
        rightPane.setPadding(new Insets(0, 0, 0, 8));

        SplitPane mainSplit = new SplitPane(leftPane, rightPane);
        mainSplit.setDividerPositions(0.32);
        root.setCenter(mainSplit);

        // Bottom actions
        autoApproveBox.setOnAction(
                e -> {
                    if (updatingAutoApprove) {
                        return;
                    }
                    String agentId = resolveActiveAgentId();
                    if (agentId != null && !agentId.isBlank()) {
                        reviewService.setReviewRequiredForAgent(
                                agentId, !autoApproveBox.isSelected());
                    }
                });

        rejectBtn.getStyleClass().add("chip-btn");
        rejectBtn.setOnAction(e -> handleRejectSelectedSingle());
        adoptBtn.getStyleClass().add("primary-btn");
        adoptBtn.setOnAction(e -> handleAdoptSelectedSingle());
        rejectAllBtn.getStyleClass().add("chip-btn");
        rejectAllBtn.setOnAction(e -> handleRejectAll());
        adoptSelectedBtn.getStyleClass().add("chip-btn");
        adoptSelectedBtn.setOnAction(e -> handleAdoptChecked());
        deferBtn.getStyleClass().add("chip-btn");
        deferBtn.setOnAction(e -> stage.close());

        Region bottomSpacer = new Region();
        HBox.setHgrow(bottomSpacer, Priority.ALWAYS);
        HBox bottomBar =
                new HBox(
                        8,
                        autoApproveBox,
                        bottomSpacer,
                        rejectBtn,
                        adoptBtn,
                        rejectAllBtn,
                        adoptSelectedBtn,
                        deferBtn);
        bottomBar.setAlignment(Pos.CENTER_LEFT);
        bottomBar.setPadding(new Insets(10, 0, 0, 0));
        root.setBottom(bottomBar);
        return root;
    }

    private ListCell<MemoryChangeProposal> createProposalCell() {
        return new ListCell<>() {
            @Override
            protected void updateItem(MemoryChangeProposal item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setGraphic(null);
                    setText(null);
                    return;
                }
                CheckBox check = new CheckBox();
                check.setSelected(Boolean.TRUE.equals(selectedIds.get(item.id())));
                check.setOnAction(
                        e -> {
                            selectedIds.put(item.id(), check.isSelected());
                            updateAdoptSelectedButton();
                        });

                Label tierBadge = new Label(item.memoryTier().displayLabel());
                tierBadge.getStyleClass().add(tierStyleClass(item.memoryTier()));
                Label actionBadge = new Label(item.action().name());
                actionBadge.getStyleClass().add("muted-badge");
                HBox badges = new HBox(4, tierBadge, actionBadge);
                badges.setAlignment(Pos.CENTER_LEFT);

                Label summary = new Label(item.summary());
                summary.setWrapText(true);
                summary.getStyleClass().add("fw-600");

                String meta =
                        item.source().displayLabel()
                                + " · "
                                + item.targetKey()
                                + " · "
                                + TIME_FMT.format(Instant.ofEpochMilli(item.createdAt()));
                Label sub = new Label(meta);
                sub.getStyleClass().add("telemetry-meta");
                sub.setWrapText(true);

                VBox body = new VBox(3, badges, summary, sub);
                HBox.setHgrow(body, Priority.ALWAYS);
                HBox row = new HBox(8, check, body);
                row.setAlignment(Pos.TOP_LEFT);
                row.setPadding(new Insets(6, 4, 6, 4));
                setGraphic(row);
                setText(null);
            }
        };
    }

    private void renderInspector(MemoryChangeProposal proposal) {
        clearStatusBanner();
        if (proposal == null) {
            clearInspector();
            return;
        }
        String meta =
                String.format(
                        "ID: %s  |  Agent: %s  |  Tier: %s  |  Source: %s  |  Action: %s  |"
                                + " Target: %s",
                        proposal.shortId(),
                        proposal.agentId(),
                        proposal.memoryTier().displayLabel(),
                        proposal.source().displayLabel(),
                        proposal.action().name(),
                        proposal.targetKey());
        metaLabel.setText(meta);

        boolean hasRationale = !proposal.rationale().isBlank();
        rationaleBox.setVisible(hasRationale);
        rationaleBox.setManaged(hasRationale);
        rationaleLabel.setText(proposal.rationale());

        String currentProposed = editedDrafts.getOrDefault(proposal.id(), proposal.afterContent());
        updatingEditor = true;
        beforeArea.setText(proposal.beforeContent());
        proposedArea.setText(currentProposed);
        proposedArea.setDisable(proposal.action() == MemoryChangeAction.REMOVE);
        resetEditBtn.setDisable(proposal.action() == MemoryChangeAction.REMOVE);
        updatingEditor = false;

        updateCharCounter(proposal, currentProposed);
        renderDiffLines(proposal.beforeContent(), currentProposed);
        syncAutoApproveCheckbox(proposal);

        rejectBtn.setDisable(false);
        adoptBtn.setDisable(false);
    }

    private void clearInspector() {
        metaLabel.setText("No pending memory change proposals.");
        rationaleBox.setVisible(false);
        rationaleBox.setManaged(false);
        diffLinesBox.getChildren().clear();
        updatingEditor = true;
        beforeArea.clear();
        proposedArea.clear();
        proposedArea.setDisable(true);
        resetEditBtn.setDisable(true);
        updatingEditor = false;
        charCounterLabel.setText("");
        rejectBtn.setDisable(true);
        adoptBtn.setDisable(true);
        syncAutoApproveCheckbox(null);
    }

    private void renderDiffLines(String before, String after) {
        diffLinesBox.getChildren().clear();
        List<MemoryDiffFormatter.DiffLine> lines = MemoryDiffFormatter.computeDiff(before, after);
        if (lines.isEmpty()) {
            Label empty = new Label("(no textual changes)");
            empty.getStyleClass().add("diff-line-context");
            diffLinesBox.getChildren().add(empty);
            return;
        }
        for (MemoryDiffFormatter.DiffLine line : lines) {
            String prefix =
                    switch (line.kind()) {
                        case ADDED -> "+ ";
                        case REMOVED -> "- ";
                        case CONTEXT -> "  ";
                    };
            Label row = new Label(prefix + line.text());
            row.setMaxWidth(Double.MAX_VALUE);
            row.setWrapText(true);
            row.getStyleClass()
                    .add(
                            switch (line.kind()) {
                                case ADDED -> "diff-line-added";
                                case REMOVED -> "diff-line-removed";
                                case CONTEXT -> "diff-line-context";
                            });
            diffLinesBox.getChildren().add(row);
        }
    }

    private void updateCharCounter(MemoryChangeProposal proposal, String text) {
        int len = text == null ? 0 : text.length();
        String label =
                switch (proposal.memoryTier()) {
                    case CURATED_MEMORY ->
                            len + " / " + CuratedMemoryStore.DEFAULT_MEMORY_CHAR_BUDGET + " chars";
                    case PROJECT_NOTE ->
                            len + " / " + MemoryService.MAX_NOTE_CONTENT_CHARS + " chars";
                    case USER_MODEL -> {
                        if (proposal.action() == MemoryChangeAction.DIALECTIC_UPDATE
                                || proposal.action() == MemoryChangeAction.CURATOR_ARCHIVE) {
                            String[] parts =
                                    DialecticUserModelingService.parseCombinedPeerSnapshot(text);
                            yield "USER.md "
                                    + parts[0].length()
                                    + "/"
                                    + DialecticUserModelingService.USER_PEER_CHAR_BUDGET
                                    + " · PROFILE.md "
                                    + parts[1].length()
                                    + "/"
                                    + DialecticUserModelingService.AGENT_PEER_CHAR_BUDGET;
                        }
                        yield len
                                + " / "
                                + DialecticUserModelingService.USER_PEER_CHAR_BUDGET
                                + " chars";
                    }
                };
        charCounterLabel.setText(label);
    }

    private void handleAdoptSelectedSingle() {
        MemoryChangeProposal selected = proposalList.getSelectionModel().getSelectedItem();
        if (selected == null) {
            return;
        }
        String edited = editedDrafts.get(selected.id());
        MemoryChangeReviewService.ReviewDecisionResult result =
                reviewService.approveProposal(selected.id(), edited);
        if (!result.success()) {
            showError(result.message());
            return;
        }
        editedDrafts.remove(selected.id());
        refreshProposals();
    }

    private void handleRejectSelectedSingle() {
        MemoryChangeProposal selected = proposalList.getSelectionModel().getSelectedItem();
        if (selected == null) {
            return;
        }
        MemoryChangeReviewService.ReviewDecisionResult result =
                reviewService.rejectProposal(selected.id());
        if (!result.success()) {
            showError(result.message());
            return;
        }
        editedDrafts.remove(selected.id());
        refreshProposals();
    }

    private void handleAdoptChecked() {
        List<String> toAdopt =
                proposalList.getItems().stream()
                        .map(MemoryChangeProposal::id)
                        .filter(id -> Boolean.TRUE.equals(selectedIds.get(id)))
                        .toList();
        if (toAdopt.isEmpty()) {
            return;
        }
        List<String> errors = new ArrayList<>();
        for (String id : toAdopt) {
            String edited = editedDrafts.get(id);
            MemoryChangeReviewService.ReviewDecisionResult result =
                    reviewService.approveProposal(id, edited);
            if (result.success()) {
                editedDrafts.remove(id);
            } else {
                errors.add(id.substring(0, Math.min(8, id.length())) + ": " + result.message());
            }
        }
        refreshProposals();
        if (!errors.isEmpty()) {
            showError("Some proposals could not be adopted:\n" + String.join("\n", errors));
        }
    }

    private void handleRejectAll() {
        List<String> allIds =
                proposalList.getItems().stream().map(MemoryChangeProposal::id).toList();
        if (allIds.isEmpty()) {
            return;
        }
        reviewService.rejectProposals(allIds);
        editedDrafts.clear();
        refreshProposals();
    }

    private void updateAdoptSelectedButton() {
        long count =
                proposalList.getItems().stream()
                        .filter(p -> Boolean.TRUE.equals(selectedIds.get(p.id())))
                        .count();
        adoptSelectedBtn.setText("Adopt Selected (" + count + ")");
        adoptSelectedBtn.setDisable(count == 0);
        rejectAllBtn.setDisable(proposalList.getItems().isEmpty());
    }

    private void syncAutoApproveCheckbox(MemoryChangeProposal proposal) {
        String agentId = proposal != null ? proposal.agentId() : fallbackAgentId;
        updatingAutoApprove = true;
        try {
            boolean required = reviewService.isReviewRequiredForAgent(agentId);
            autoApproveBox.setSelected(!required);
            autoApproveBox.setDisable(agentId == null || agentId.isBlank());
        } catch (Exception e) {
            LOGGER.log(Level.FINE, "Failed to read memoryReviewRequired setting", e);
        } finally {
            updatingAutoApprove = false;
        }
    }

    private String resolveActiveAgentId() {
        MemoryChangeProposal selected = proposalList.getSelectionModel().getSelectedItem();
        return selected != null && !selected.agentId().isBlank()
                ? selected.agentId()
                : fallbackAgentId;
    }

    private void showError(String message) {
        statusBanner.setText(message);
        statusBanner.setVisible(true);
        statusBanner.setManaged(true);
    }

    private void clearStatusBanner() {
        statusBanner.setText("");
        statusBanner.setVisible(false);
        statusBanner.setManaged(false);
    }

    private static String tierStyleClass(MemoryChangeTier tier) {
        return switch (tier) {
            case CURATED_MEMORY -> "tier-curated";
            case PROJECT_NOTE -> "tier-project-note";
            case USER_MODEL -> "tier-user-model";
        };
    }
}
