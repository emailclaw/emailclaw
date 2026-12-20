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

import ai.emailclaw.emailclaw.model.AgentInfo;
import ai.emailclaw.emailclaw.model.ChatSessionInfo;
import ai.emailclaw.emailclaw.model.ModelExecutionMode;
import ai.emailclaw.emailclaw.model.ModelInfo;
import ai.emailclaw.emailclaw.model.ModelRef;
import ai.emailclaw.emailclaw.model.OrchestratorSettings;
import ai.emailclaw.emailclaw.model.ProviderInfo;
import ai.emailclaw.emailclaw.model.ProviderStatus;
import ai.emailclaw.emailclaw.service.ProviderService;
import ai.emailclaw.emailclaw.service.orchestrator.ModelRoutingService;
import ai.emailclaw.emailclaw.service.orchestrator.ResolvedExecutionPlan;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.StageStyle;

/**
 * Reusable component for selecting an LLM provider and model.
 */
public class ModelSelectionComponent extends Button {
    private static final Logger LOGGER = Logger.getLogger(ModelSelectionComponent.class.getName());

    /**
     * Selection payload returned when the user chooses the Orchestrator row or resets to Agent
     * default from the conversation model menu.
     */
    public record OrchestratorSelection(
            ModelExecutionMode mode, ModelRef orchestratorOverride, ModelRef executorOverride) {}

    private final ProviderService providerService;
    private BiConsumer<ProviderInfo, ModelInfo> onModelSelected;
    private ModelRoutingService modelRoutingService;
    private Supplier<AgentInfo> agentSupplier;
    private Supplier<ChatSessionInfo> sessionSupplier;
    private Consumer<OrchestratorSelection> onOrchestratorSelected;
    private Runnable onOpenOrchestratorSettings;

    public ModelSelectionComponent(String text, ProviderService providerService) {
        super(text);
        this.providerService = providerService;
        this.setOnAction(e -> showModelDialog());
    }

    public void setOnModelSelected(BiConsumer<ProviderInfo, ModelInfo> onModelSelected) {
        this.onModelSelected = onModelSelected;
    }

    /**
     * Enables the pinned top Orchestrator row in the model picker dialog (for per-conversation
     * Orchestrator selection and planner-model override, matching Antigravity's model menu).
     */
    public void enableOrchestratorMenu(
            ModelRoutingService modelRoutingService,
            Supplier<AgentInfo> agentSupplier,
            Supplier<ChatSessionInfo> sessionSupplier,
            Consumer<OrchestratorSelection> onOrchestratorSelected,
            Runnable onOpenOrchestratorSettings) {
        this.modelRoutingService = modelRoutingService;
        this.agentSupplier = agentSupplier;
        this.sessionSupplier = sessionSupplier;
        this.onOrchestratorSelected = onOrchestratorSelected;
        this.onOpenOrchestratorSettings = onOpenOrchestratorSettings;
    }

    private void showModelDialog() {
        LOGGER.info("Open model selection dialog");
        Dialog<Void> dialog = new Dialog<>();
        dialog.initModality(Modality.APPLICATION_MODAL);
        dialog.initOwner(this.getScene().getWindow());
        dialog.initStyle(StageStyle.UTILITY);
        dialog.setTitle("Select a model");
        dialog.getDialogPane().setPrefWidth(680);
        dialog.getDialogPane().setMinWidth(680);
        dialog.getDialogPane().setPrefHeight(800);
        dialog.getDialogPane().setMinHeight(800);

        TabPane tabPane = new TabPane();
        tabPane.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);

        CheckBox useOrchestratorCheck = null;
        boolean initiallyUsingOrchestrator = false;
        VBox rootBox = new VBox(10);
        if (modelRoutingService != null && onOrchestratorSelected != null) {
            AgentInfo agent = agentSupplier != null ? agentSupplier.get() : null;
            ChatSessionInfo session = sessionSupplier != null ? sessionSupplier.get() : null;
            ResolvedExecutionPlan currentPlan = modelRoutingService.resolve(agent, session);
            initiallyUsingOrchestrator = currentPlan.isOrchestratorActive();
            useOrchestratorCheck = new CheckBox("Use Orchestrator");
            useOrchestratorCheck.setSelected(initiallyUsingOrchestrator);
            rootBox.getChildren()
                    .add(buildOrchestratorRow(dialog, currentPlan, useOrchestratorCheck));
        }

        final CheckBox orchestratorCheckRef = useOrchestratorCheck;
        final boolean wasUsingOrchestrator = initiallyUsingOrchestrator;

        Tab proTab = new Tab();
        proTab.setText("PRO");
        VBox proContent = createModelTabContent(false, orchestratorCheckRef);
        proTab.setContent(proContent);

        Tab freeTab = new Tab();
        freeTab.setText("FREE");
        VBox freeContent = createModelTabContent(true, orchestratorCheckRef);
        freeTab.setContent(freeContent);

        if (orchestratorCheckRef != null) {
            orchestratorCheckRef
                    .selectedProperty()
                    .addListener(
                            (obs, oldVal, selected) -> {
                                if (Boolean.TRUE.equals(selected)) {
                                    clearTabListSelection(proContent);
                                    clearTabListSelection(freeContent);
                                }
                            });
        }

        tabPane.getTabs().addAll(freeTab, proTab);
        rootBox.getChildren().add(tabPane);
        VBox.setVgrow(tabPane, Priority.ALWAYS);
        dialog.getDialogPane().setContent(rootBox);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.CANCEL, ButtonType.OK);

        dialog.setOnShown(
                event ->
                        Platform.runLater(
                                () -> {
                                    if (dialog.getDialogPane().getScene() == null) {
                                        return;
                                    }
                                    if (dialog.getDialogPane().getScene().getWindow()
                                            instanceof Stage stage) {
                                        stage.setMinHeight(760);
                                        stage.sizeToScene();
                                        if (stage.getHeight() < 760) {
                                            stage.setHeight(760);
                                        }
                                    }
                                }));

        dialog.setResultConverter(
                button -> {
                    if (button == ButtonType.OK) {
                        if (orchestratorCheckRef != null && orchestratorCheckRef.isSelected()) {
                            onOrchestratorSelected.accept(
                                    new OrchestratorSelection(
                                            ModelExecutionMode.ORCHESTRATOR,
                                            ModelRef.empty(),
                                            ModelRef.empty()));
                            return null;
                        }
                        boolean modelPicked = false;
                        Tab activeTab = tabPane.getSelectionModel().getSelectedItem();
                        if (activeTab != null
                                && activeTab.getContent() instanceof VBox tabContent) {
                            @SuppressWarnings("unchecked")
                            ListView<String> listView =
                                    (ListView<String>)
                                            tabContent.getChildren().stream()
                                                    .filter(n -> n instanceof ListView)
                                                    .findFirst()
                                                    .orElse(null);
                            if (listView != null
                                    && listView.getSelectionModel().getSelectedItem() != null) {
                                String item = listView.getSelectionModel().getSelectedItem();
                                String[] parts = item.split("\\|");
                                if (parts.length == 3) {
                                    ProviderInfo provider =
                                            providerService.listProviders().stream()
                                                    .filter(p -> p.getId().equals(parts[1]))
                                                    .findFirst()
                                                    .orElse(null);
                                    if (provider != null) {
                                        ModelInfo model =
                                                provider.allModels().stream()
                                                        .filter(m -> m.getId().equals(parts[2]))
                                                        .findFirst()
                                                        .orElse(null);
                                        if (model != null) {
                                            modelPicked = true;
                                            if (onModelSelected != null) {
                                                onModelSelected.accept(provider, model);
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (!modelPicked
                                && orchestratorCheckRef != null
                                && wasUsingOrchestrator
                                && !orchestratorCheckRef.isSelected()) {
                            onOrchestratorSelected.accept(
                                    new OrchestratorSelection(
                                            ModelExecutionMode.SINGLE,
                                            ModelRef.empty(),
                                            ModelRef.empty()));
                        }
                    }
                    return null;
                });
        dialog.showAndWait();
    }

    private static void clearTabListSelection(VBox tabContent) {
        if (tabContent == null) {
            return;
        }
        tabContent.getChildren().stream()
                .filter(n -> n instanceof ListView)
                .map(n -> (ListView<?>) n)
                .findFirst()
                .ifPresent(lv -> lv.getSelectionModel().clearSelection());
    }

    private VBox createModelTabContent(boolean isFreeTab, CheckBox useOrchestratorCheck) {
        VBox tabContent = new VBox(8);
        tabContent.setPadding(new Insets(12));
        TextField filter = new TextField();
        filter.setPromptText("Search provider or model...");

        if (isFreeTab) {
            Label warningLabel =
                    new Label(
                            "Free models may have rate limits and limited availability. Refer to"
                                    + " the provider for details.");
            warningLabel.setStyle(
                    "-fx-text-fill: #ff6f00; -fx-padding: 8; -fx-background-color: #fff3e0;"
                        + " -fx-border-radius: 4; -fx-border-color: #ffb74d; -fx-border-width: 1;");
            warningLabel.setWrapText(true);
            tabContent.getChildren().add(warningLabel);
        }

        ListView<String> listView = new ListView<>();
        listView.setPrefHeight(500);
        listView.setMinHeight(480);

        List<String> allItems = new ArrayList<>();
        Map<String, List<String>> groupedItems = new LinkedHashMap<>();
        providerService.listProviders().stream()
                .filter(p -> ProviderStatus.READY_WITH_MODELS == providerService.status(p))
                .forEach(
                        provider -> {
                            List<String> providerModels = new ArrayList<>();
                            provider.allModels()
                                    .forEach(
                                            model -> {
                                                boolean isFreeModel =
                                                        model.isFree() || provider.isFreeTier();
                                                if (isFreeModel == isFreeTab) {
                                                    providerModels.add(
                                                            provider.getName()
                                                                    + " / "
                                                                    + model.getName()
                                                                    + "|"
                                                                    + provider.getId()
                                                                    + "|"
                                                                    + model.getId());
                                                }
                                            });
                            if (!providerModels.isEmpty()) {
                                groupedItems.put(provider.getName(), providerModels);
                                allItems.addAll(providerModels);
                            }
                        });
        listView.getItems().setAll(allItems);

        listView.setCellFactory(
                view ->
                        new ListCell<String>() {
                            @Override
                            protected void updateItem(String item, boolean empty) {
                                super.updateItem(item, empty);
                                if (empty || item == null) {
                                    setText(null);
                                    setStyle("");
                                } else {
                                    String[] parts = item.split("\\|");
                                    if (parts.length >= 1) {
                                        setText(parts[0]);
                                        setStyle("");
                                    }
                                }
                            }
                        });

        if (useOrchestratorCheck != null) {
            listView.getSelectionModel()
                    .selectedItemProperty()
                    .addListener(
                            (obs, oldSel, newSel) -> {
                                if (newSel != null && useOrchestratorCheck.isSelected()) {
                                    useOrchestratorCheck.setSelected(false);
                                }
                            });
        }

        filter.textProperty()
                .addListener(
                        (obs, oldText, newText) -> {
                            String query = newText == null ? "" : newText.toLowerCase();
                            listView.getItems()
                                    .setAll(
                                            allItems.stream()
                                                    .filter(it -> it.toLowerCase().contains(query))
                                                    .toList());
                        });
        tabContent.getChildren().addAll(filter, listView);
        VBox.setVgrow(listView, Priority.ALWAYS);
        return tabContent;
    }

    private VBox buildOrchestratorRow(
            Dialog<Void> dialog, ResolvedExecutionPlan currentPlan, CheckBox useOrchestratorCheck) {
        VBox card = new VBox(6);
        card.setPadding(new Insets(10, 12, 10, 12));
        card.setStyle(
                "-fx-background-color: #eef2ff; -fx-border-color: #818cf8; -fx-border-radius: 8;"
                        + " -fx-background-radius: 8;");

        OrchestratorSettings globalSettings = modelRoutingService.getGlobalSettings();

        String plannerLabel =
                currentPlan.isOrchestratorActive() && currentPlan.primarySpec() != null
                        ? currentPlan.primarySpec().displayName()
                        : (globalSettings.getOrchestratorModel().isConfigured()
                                ? globalSettings.getOrchestratorModel().displayLabel()
                                : "Use Agent/Global Planner");
        String executorLabel =
                currentPlan.isOrchestratorActive() && currentPlan.executorSpec() != null
                        ? currentPlan.executorSpec().displayName()
                        : (globalSettings.getExecutorModel().isConfigured()
                                ? globalSettings.getExecutorModel().displayLabel()
                                : "Not configured");

        Label titleLabel = new Label("Orchestrator (Dual-Model: Planner + Fast Executor)");
        titleLabel.setStyle("-fx-font-weight: bold; -fx-font-size: 13; -fx-text-fill: #312e81;");

        Label pairLabel =
                new Label("Planner: " + plannerLabel + "   ->   Executor: " + executorLabel);
        pairLabel.setStyle("-fx-font-size: 12; -fx-text-fill: #4338ca;");
        pairLabel.setWrapText(true);

        useOrchestratorCheck.setStyle("-fx-font-weight: bold; -fx-text-fill: #312e81;");

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        HBox actions = new HBox(8, useOrchestratorCheck, spacer);
        actions.setAlignment(Pos.CENTER_LEFT);
        if (onOpenOrchestratorSettings != null) {
            Button settingsBtn = new Button("Orchestrator Settings");
            settingsBtn.getStyleClass().add("chip-btn");
            settingsBtn.setOnAction(
                    e -> {
                        dialog.close();
                        onOpenOrchestratorSettings.run();
                    });
            actions.getChildren().add(settingsBtn);
        }

        card.getChildren().addAll(titleLabel, pairLabel, actions);
        return card;
    }
}
