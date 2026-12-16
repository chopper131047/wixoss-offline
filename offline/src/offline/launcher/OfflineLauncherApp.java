package offline.launcher;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.Rectangle2D;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.Separator;
import javafx.scene.control.TextField;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Screen;
import javafx.stage.Stage;
import offline.ai.AiDeckAnalyzer;
import offline.ai.AiDeckPlaybook;
import offline.ai.LlmDecisionProvider;
import offline.common.OfflineConfig;
import offline.server.DeckFileLoader;
import offline.server.GameSession;
import offline.server.OfflineServerMain;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.stream.Stream;

/**
 * Offline 2-Player Deck Selector & Match Launcher GUI for Open!batoru.
 */
public final class OfflineLauncherApp extends Application {

    private static final Path CONFIG_PATH = Path.of("offline", "launcher.cfg");
    private static final Path DECKS_DIR = Path.of("decks");

    private static final String MODE_VS_AI = "VS AI (Single Window)";
    private static final String MODE_AI_VS_AI = "AI vs AI (Watch Bots)";
    private static final String MODE_SOLO_2P = "2-Side Solo (Dual Windows)";

    private static final String ENGINE_HEURISTIC = "HEURISTIC (Offline)";
    private static final String ENGINE_LLM_HYBRID = "LLM Hybrid (Ollama / API)";

    private static final String PRESET_OLLAMA = "Ollama (Local)";
    private static final String PRESET_GEMINI = "Gemini API";
    private static final String PRESET_NVIDIA = "NVIDIA NIM API";
    private static final String PRESET_OPENAI = "OpenAI / Custom";

    private ComboBox<String> modeCombo;
    private ComboBox<String> aiDifficultyCombo;
    private ComboBox<String> aiEngineCombo;
    private CheckBox hideAiWindowCheck;

    private GridPane llmGrid;
    private ComboBox<String> llmPresetCombo;
    private TextField llmEndpointField;
    private ComboBox<String> llmModelCombo;
    private PasswordField llmApiKeyField;
    private Button llmTestBtn;
    private Button llmAnalyzeBtn;
    private Label p1RoleLabel;
    private Label p2RoleLabel;
    private Label subHeaderLabel;

    private ComboBox<String> p1DeckCombo;
    private ComboBox<String> p2DeckCombo;
    private TextField p1NameField;
    private TextField p2NameField;
    private Label p1SummaryLabel;
    private Label p2SummaryLabel;

    private ComboBox<String> formatCombo;
    private ComboBox<String> startingCombo;
    private CheckBox allowRestrictedCheck;
    private CheckBox allowUnreleasedCheck;
    private CheckBox sideBySideCheck;

    private Button startButton;
    private Button stopButton;
    private Label statusLabel;

    private OfflineServerMain activeServer;
    private Process p1Process;
    private Process p2Process;
    private volatile boolean llmAutoCheckedOnShow = false;
    private int matchCounter = 0;
    private volatile boolean cardsReady = false;

    @Override
    public void start(Stage stage) {
        stage.setTitle("Open!batoru — Offline Launcher (VS AI / 2-Side Solo)");

        VBox root = new VBox(12);
        root.setPadding(new Insets(16));
        root.setStyle("-fx-background-color: #1e222a; -fx-font-family: 'Segoe UI', Verdana, sans-serif; -fx-font-size: 13px;");

        Label header = new Label("Open!batoru Offline Launcher");
        header.setStyle("-fx-text-fill: #e6edf3; -fx-font-size: 18px; -fx-font-weight: bold;");

        subHeaderLabel = new Label("เลือกโหมด (VS AI หรือเล่น 2 ฝั่งเอง) และเลือกเด็คทั้ง 2 ฝั่งเพื่อเริ่มเล่นแบบ Offline 100%");
        subHeaderLabel.setStyle("-fx-text-fill: #9aa4b2; -fx-font-size: 12px;");

        // Play Mode & AI Settings Bar
        HBox modeBar = new HBox(12);
        modeBar.setAlignment(Pos.CENTER_LEFT);
        modeBar.setPadding(new Insets(10));
        modeBar.setStyle("-fx-background-color: #262b36; -fx-background-radius: 8;");

        modeCombo = new ComboBox<>(FXCollections.observableArrayList(MODE_VS_AI, MODE_AI_VS_AI, MODE_SOLO_2P));
        modeCombo.setValue(MODE_VS_AI);
        aiDifficultyCombo = new ComboBox<>(FXCollections.observableArrayList("EASY", "NORMAL", "HARD"));
        aiDifficultyCombo.setValue("NORMAL");
        aiEngineCombo = new ComboBox<>(FXCollections.observableArrayList(ENGINE_HEURISTIC, ENGINE_LLM_HYBRID));
        aiEngineCombo.setValue(ENGINE_HEURISTIC);
        hideAiWindowCheck = styledCheckBox("Hide AI Window", true);

        modeBar.getChildren().addAll(
                styledLabel("Mode:"), modeCombo,
                styledLabel("Difficulty:"), aiDifficultyCombo,
                styledLabel("Brain:"), aiEngineCombo,
                hideAiWindowCheck
        );

        // Hybrid LLM Settings Grid (Default Preset: Ollama Local)
        llmGrid = new GridPane();
        llmGrid.setHgap(10);
        llmGrid.setVgap(6);
        llmGrid.setPadding(new Insets(8, 10, 8, 10));
        llmGrid.setStyle("-fx-background-color: #212631; -fx-background-radius: 8; -fx-border-color: #30363d; -fx-border-radius: 8;");

        llmPresetCombo = new ComboBox<>(FXCollections.observableArrayList(PRESET_OLLAMA, PRESET_GEMINI, PRESET_NVIDIA, PRESET_OPENAI));
        llmPresetCombo.setValue(PRESET_OLLAMA);
        llmEndpointField = styledTextField(OfflineConfig.DEFAULT_LLM_ENDPOINT);
        GridPane.setHgrow(llmEndpointField, Priority.ALWAYS);
        llmModelCombo = new ComboBox<>(FXCollections.observableArrayList("qwen3:4b", "qwen2.5:3b", "gemma3:4b", "qwen2.5:7b"));
        llmModelCombo.setEditable(true);
        llmModelCombo.setValue(OfflineConfig.DEFAULT_LLM_MODEL);
        llmModelCombo.setPrefWidth(175);
        llmApiKeyField = new PasswordField();
        llmApiKeyField.setPromptText("Optional for Ollama");
        llmApiKeyField.setStyle("-fx-background-color: #161b22; -fx-text-fill: #e6edf3; -fx-border-color: #30363d; -fx-border-radius: 4;");
        llmApiKeyField.setPrefWidth(175);
        llmTestBtn = styledSmallButton("Detect / Test");
        llmTestBtn.setOnAction(e -> testLlmConnection());
        llmAnalyzeBtn = styledSmallButton("Analyze AI Deck");
        llmAnalyzeBtn.setOnAction(e -> analyzeAiDecksManual());

        llmPresetCombo.setOnAction(e -> applyLlmPreset(llmPresetCombo.getValue()));

        llmGrid.add(styledLabel("LLM Preset:"), 0, 0);
        llmGrid.add(llmPresetCombo, 1, 0);
        llmGrid.add(styledLabel("Model:"), 2, 0);
        llmGrid.add(llmModelCombo, 3, 0);
        llmGrid.add(new HBox(6, llmTestBtn, llmAnalyzeBtn), 4, 0);
        llmGrid.add(styledLabel("Endpoint:"), 0, 1);
        llmGrid.add(llmEndpointField, 1, 1, 2, 1);
        llmGrid.add(llmApiKeyField, 3, 1, 2, 1);

        // Deck Selection Grid
        GridPane deckGrid = new GridPane();
        deckGrid.setHgap(10);
        deckGrid.setVgap(8);
        deckGrid.setPadding(new Insets(10));
        deckGrid.setStyle("-fx-background-color: #262b36; -fx-background-radius: 8;");

        p1NameField = styledTextField("Player 1");
        p1NameField.setPrefWidth(130);
        p1DeckCombo = new ComboBox<>();
        p1DeckCombo.setMaxWidth(Double.MAX_VALUE);
        p1DeckCombo.setEditable(true);
        GridPane.setHgrow(p1DeckCombo, Priority.ALWAYS);
        Button p1Browse = styledSmallButton("Browse...");
        p1SummaryLabel = summaryLabel("Loading card database...");

        p2NameField = styledTextField("AI Opponent");
        p2NameField.setPrefWidth(130);
        p2DeckCombo = new ComboBox<>();
        p2DeckCombo.setMaxWidth(Double.MAX_VALUE);
        p2DeckCombo.setEditable(true);
        GridPane.setHgrow(p2DeckCombo, Priority.ALWAYS);
        Button p2Browse = styledSmallButton("Browse...");
        p2SummaryLabel = summaryLabel("Loading card database...");

        Button refreshBtn = styledSmallButton("Refresh Decks");
        refreshBtn.setOnAction(e -> refreshDeckList());

        p1RoleLabel = styledLabel("Player (You - HOST):");
        p2RoleLabel = styledLabel("AI Opponent (GUEST):");

        deckGrid.add(p1RoleLabel, 0, 0);
        deckGrid.add(p1NameField, 1, 0);
        deckGrid.add(p1DeckCombo, 2, 0);
        deckGrid.add(p1Browse, 3, 0);
        deckGrid.add(p1SummaryLabel, 2, 1, 2, 1);

        deckGrid.add(p2RoleLabel, 0, 2);
        deckGrid.add(p2NameField, 1, 2);
        deckGrid.add(p2DeckCombo, 2, 2);
        deckGrid.add(p2Browse, 3, 2);
        deckGrid.add(p2SummaryLabel, 2, 3, 2, 1);

        HBox refreshRow = new HBox(refreshBtn);
        refreshRow.setAlignment(Pos.CENTER_RIGHT);
        deckGrid.add(refreshRow, 2, 4, 2, 1);

        p1Browse.setOnAction(e -> browseDeck(stage, p1DeckCombo));
        p2Browse.setOnAction(e -> browseDeck(stage, p2DeckCombo));
        p1DeckCombo.valueProperty().addListener((obs, o, n) -> updateDeckSummary(n, p1SummaryLabel));
        p2DeckCombo.valueProperty().addListener((obs, o, n) -> updateDeckSummary(n, p2SummaryLabel));

        // Match Settings Grid
        GridPane optGrid = new GridPane();
        optGrid.setHgap(12);
        optGrid.setVgap(8);
        optGrid.setPadding(new Insets(10));
        optGrid.setStyle("-fx-background-color: #262b36; -fx-background-radius: 8;");

        formatCombo = new ComboBox<>(FXCollections.observableArrayList("DIVA", "KEY", "ALLSTAR"));
        formatCombo.setValue("DIVA");
        startingCombo = new ComboBox<>(FXCollections.observableArrayList("RANDOM", "HOST", "GUEST"));
        startingCombo.setValue("RANDOM");

        allowRestrictedCheck = styledCheckBox("Allow Restricted Cards", true);
        allowUnreleasedCheck = styledCheckBox("Allow Unreleased Cards", true);
        sideBySideCheck = styledCheckBox("Auto Arrange Left / Right Windows", true);

        optGrid.add(styledLabel("Format:"), 0, 0);
        optGrid.add(formatCombo, 1, 0);
        optGrid.add(styledLabel("Starting Player:"), 2, 0);
        optGrid.add(startingCombo, 3, 0);

        HBox checks = new HBox(16, allowRestrictedCheck, allowUnreleasedCheck, sideBySideCheck);
        optGrid.add(checks, 0, 1, 4, 1);

        // Action buttons
        startButton = new Button("Start VS AI Match");
        startButton.setStyle("-fx-background-color: #2ea043; -fx-text-fill: white; -fx-font-weight: bold; -fx-font-size: 14px; -fx-padding: 8 20; -fx-background-radius: 6;");
        startButton.setDisable(true);
        startButton.setOnAction(e -> startMatch());

        stopButton = new Button("Stop Match / Close Windows");
        stopButton.setStyle("-fx-background-color: #da3633; -fx-text-fill: white; -fx-font-weight: bold; -fx-font-size: 13px; -fx-padding: 8 16; -fx-background-radius: 6;");
        stopButton.setDisable(true);
        stopButton.setOnAction(e -> stopActiveMatch());

        HBox btnRow = new HBox(12, startButton, stopButton);
        btnRow.setAlignment(Pos.CENTER);

        statusLabel = new Label("Initializing card database...");
        statusLabel.setStyle("-fx-text-fill: #79c0ff; -fx-font-size: 12px;");

        root.getChildren().addAll(header, subHeaderLabel, new Separator(), modeBar, llmGrid, deckGrid, optGrid, btnRow, statusLabel);

        modeCombo.valueProperty().addListener((obs, o, n) -> updateModeUi());
        aiEngineCombo.valueProperty().addListener((obs, o, n) -> updateModeUi());
        hideAiWindowCheck.selectedProperty().addListener((obs, o, n) -> updateModeUi());

        refreshDeckList();
        loadSavedConfig();
        updateModeUi();

        Scene scene = new Scene(root, 860, 560);
        stage.setScene(scene);
        stage.setOnCloseRequest(e -> stopActiveMatch());
        stage.show();

        // Load card database on background thread so UI appears immediately
        Thread loader = new Thread(() -> {
            try {
                DeckFileLoader.ensureCardsLoaded();
                cardsReady = true;
                Platform.runLater(() -> {
                    startButton.setDisable(false);
                    statusLabel.setText("Ready! Select decks for both players and click Start Offline 2P Match.");
                    updateDeckSummary(p1DeckCombo.getValue(), p1SummaryLabel);
                    updateDeckSummary(p2DeckCombo.getValue(), p2SummaryLabel);
                });
            } catch (Exception ex) {
                Platform.runLater(() -> {
                    statusLabel.setText("Error loading cards: " + ex.getMessage());
                    statusLabel.setStyle("-fx-text-fill: #f85149;");
                });
            }
        }, "OfflineLauncher-CardLoader");
        loader.setDaemon(true);
        loader.start();
    }

    private void refreshDeckList() {
        List<String> items = new ArrayList<>();
        if (Files.isDirectory(DECKS_DIR)) {
            try (Stream<Path> s = Files.walk(DECKS_DIR)) {
                s.filter(Files::isRegularFile)
                 .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".deck"))
                 .sorted(Comparator
                         .comparingInt((Path p) -> DECKS_DIR.equals(p.getParent()) ? 0 : 1)
                         .thenComparing(p -> DECKS_DIR.relativize(p).toString().toLowerCase()))
                 .forEach(p -> items.add(p.toString()));
            } catch (Exception e) {
                System.err.println("[OfflineLauncher] Failed to list decks: " + e);
            }
        }
        String prev1 = p1DeckCombo.getValue();
        String prev2 = p2DeckCombo.getValue();
        p1DeckCombo.setItems(FXCollections.observableArrayList(items));
        p2DeckCombo.setItems(FXCollections.observableArrayList(items));

        if (prev1 != null && !prev1.isEmpty()) p1DeckCombo.setValue(prev1);
        else if (!items.isEmpty()) p1DeckCombo.setValue(items.get(0));

        if (prev2 != null && !prev2.isEmpty()) p2DeckCombo.setValue(prev2);
        else if (items.size() > 1) p2DeckCombo.setValue(items.get(1));
        else if (!items.isEmpty()) p2DeckCombo.setValue(items.get(0));
    }

    private void browseDeck(Stage stage, ComboBox<String> target) {
        FileChooser fc = new FileChooser();
        fc.setTitle("Select WIXOSS Deck (.deck)");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("Open!batoru Deck (*.deck)", "*.deck"));
        if (Files.isDirectory(DECKS_DIR)) {
            fc.setInitialDirectory(DECKS_DIR.toFile());
        }
        File chosen = fc.showOpenDialog(stage);
        if (chosen != null) {
            target.setValue(chosen.getAbsolutePath());
        }
    }

    private void updateDeckSummary(String deckPathStr, Label label) {
        if (!cardsReady) return;
        if (deckPathStr == null || deckPathStr.trim().isEmpty()) {
            label.setText("No deck selected");
            return;
        }
        Path p = Path.of(deckPathStr.trim());
        if (!Files.exists(p)) {
            label.setText("File not found: " + deckPathStr);
            label.setStyle("-fx-text-fill: #f85149; -fx-font-size: 11px;");
            return;
        }
        try {
            DeckFileLoader.ParsedDeck d = DeckFileLoader.loadDeck(p);
            String center = d.lrigDeck.isEmpty() ? "?" : d.lrigDeck.get(0);
            String assist = d.hasAssistLRIG ? " + 2 Assist LRIGs" : "";
            String pbTag = "";
            AiDeckPlaybook cached = AiDeckAnalyzer.getCachedLlmPlaybookForDeckFile(p);
            if (cached != null) {
                pbTag = " | Playbook: " + cached.toShortStatusSummary();
            } else if (isLlmHybridSelected() && (isVsAiMode() || isAiVsAiMode())) {
                pbTag = " | Playbook: Auto-analyze on Start";
            }
            label.setText("Main: " + d.mainDeck.size() + " | LRIG: " + d.lrigDeck.size()
                    + " (Center: " + center + assist + ")" + pbTag);
            label.setStyle("-fx-text-fill: #8b949e; -fx-font-size: 11px;");
        } catch (Exception ex) {
            label.setText("Invalid deck: " + ex.getMessage());
            label.setStyle("-fx-text-fill: #f85149; -fx-font-size: 11px;");
        }
    }

    private void startMatch() {
        String d1Str = p1DeckCombo.getValue();
        String d2Str = p2DeckCombo.getValue();
        if (d1Str == null || d1Str.trim().isEmpty() || d2Str == null || d2Str.trim().isEmpty()) {
            showError("Please select decks for both Player 1 and Player 2.");
            return;
        }
        Path d1 = Path.of(d1Str.trim());
        Path d2 = Path.of(d2Str.trim());
        if (!Files.exists(d1) || !Files.exists(d2)) {
            showError("One or both deck files could not be found.");
            return;
        }

        stopActiveMatch();
        saveConfig();

        boolean vsAi = isVsAiMode();
        boolean aiVsAi = isAiVsAiMode();
        boolean useLlm = isLlmHybridSelected();
        if (useLlm && (vsAi || aiVsAi)) {
            final String endpoint = llmEndpointField.getText().trim();
            final String model = getSelectedLlmModel();
            final String apiKey = llmApiKeyField.getText().trim();
            startButton.setDisable(true);
            llmAnalyzeBtn.setDisable(true);
            statusLabel.setStyle("-fx-text-fill: #79c0ff; -fx-font-size: 12px;");
            statusLabel.setText("Checking AI (LLM) connection...");

            Thread preflight = new Thread(() -> {
                LlmCheckResult check = checkLlmAvailability(endpoint, model, apiKey, true);
                Platform.runLater(() -> {
                    if (check.status == LlmStatus.OK) {
                        proceedWithLlmAnalysisOrLaunch(d1, d2, vsAi, aiVsAi, endpoint, model, apiKey);
                    } else {
                        startButton.setDisable(false);
                        llmAnalyzeBtn.setDisable(false);
                        statusLabel.setStyle("-fx-text-fill: #f85149; -fx-font-size: 12px;");
                        statusLabel.setText(check.message);

                        Alert alert = new Alert(Alert.AlertType.CONFIRMATION);
                        alert.setTitle("AI (LLM) Not Connected");
                        alert.setHeaderText("LLM AI is currently unavailable (" + check.status.name() + ")");
                        alert.setContentText(check.message
                                + "\n\nIf you continue, the AI will fall back to Heuristic AI only (without using " + model + ").");
                        ButtonType cancelBtn = new ButtonType("Cancel (Start Ollama First)", ButtonBar.ButtonData.CANCEL_CLOSE);
                        ButtonType continueBtn = new ButtonType("Continue with Heuristic AI", ButtonBar.ButtonData.OK_DONE);
                        alert.getButtonTypes().setAll(cancelBtn, continueBtn);

                        Optional<ButtonType> choice = alert.showAndWait();
                        if (choice.isPresent() && choice.get() == continueBtn) {
                            statusLabel.setStyle("-fx-text-fill: #d29922; -fx-font-size: 12px;");
                            statusLabel.setText("LLM unavailable — starting match with Heuristic AI fallback.");
                            launchMatchNow(d1, d2);
                        }
                    }
                });
            }, "OfflineLauncher-LlmPreflight");
            preflight.setDaemon(true);
            preflight.start();
            return;
        }

        launchMatchNow(d1, d2);
    }

    private void proceedWithLlmAnalysisOrLaunch(Path d1, Path d2, boolean vsAi, boolean aiVsAi,
                                                String endpoint, String model, String apiKey) {
        List<Path> toAnalyze = new ArrayList<>();
        if (aiVsAi && AiDeckAnalyzer.getCachedLlmPlaybookForDeckFile(d1) == null) {
            toAnalyze.add(d1);
        }
        if ((vsAi || aiVsAi) && !toAnalyze.contains(d2) && AiDeckAnalyzer.getCachedLlmPlaybookForDeckFile(d2) == null) {
            toAnalyze.add(d2);
        }
        if (!toAnalyze.isEmpty()) {
            startButton.setDisable(true);
            llmAnalyzeBtn.setDisable(true);
            statusLabel.setStyle("-fx-text-fill: #79c0ff; -fx-font-size: 12px;");
            statusLabel.setText("Analyzing " + toAnalyze.size() + " AI deck(s) with " + model
                    + " before starting match (first time only, cached afterward)...");

            Thread t = new Thread(() -> {
                for (Path deckPath : toAnalyze) {
                    AiDeckAnalyzer.loadOrSynthesizeBlocking(
                            deckPath, endpoint, model, apiKey, OfflineConfig.DEFAULT_LLM_ANALYSIS_TIMEOUT_MS, false);
                }
                Platform.runLater(() -> {
                    startButton.setDisable(false);
                    llmAnalyzeBtn.setDisable(false);
                    updateDeckSummary(p1DeckCombo.getValue(), p1SummaryLabel);
                    updateDeckSummary(p2DeckCombo.getValue(), p2SummaryLabel);
                    launchMatchNow(d1, d2);
                });
            }, "OfflineLauncher-PreGameAnalyze");
            t.setDaemon(true);
            t.start();
            return;
        }
        startButton.setDisable(false);
        llmAnalyzeBtn.setDisable(false);
        launchMatchNow(d1, d2);
    }

    private void analyzeAiDecksManual() {
        if (!cardsReady) return;
        List<Path> targets = new ArrayList<>();
        String d1Str = p1DeckCombo.getValue();
        String d2Str = p2DeckCombo.getValue();
        if (isAiVsAiMode() && d1Str != null && !d1Str.trim().isEmpty()) {
            Path p1 = Path.of(d1Str.trim());
            if (Files.exists(p1)) targets.add(p1);
        }
        if (d2Str != null && !d2Str.trim().isEmpty()) {
            Path p2 = Path.of(d2Str.trim());
            if (Files.exists(p2) && !targets.contains(p2)) targets.add(p2);
        }
        if (targets.isEmpty()) {
            showError("Please select a valid AI deck first.");
            return;
        }
        final String endpoint = llmEndpointField.getText().trim();
        final String model = getSelectedLlmModel();
        final String apiKey = llmApiKeyField.getText().trim();
        llmAnalyzeBtn.setDisable(true);
        startButton.setDisable(true);
        statusLabel.setStyle("-fx-text-fill: #79c0ff; -fx-font-size: 12px;");
        statusLabel.setText("Analyzing AI deck with " + model + "...");

        Thread t = new Thread(() -> {
            List<String> summaries = new ArrayList<>();
            boolean anyLlm = false;
            for (Path deckPath : targets) {
                AiDeckPlaybook pb = AiDeckAnalyzer.loadOrSynthesizeBlocking(
                        deckPath, endpoint, model, apiKey, OfflineConfig.DEFAULT_LLM_ANALYSIS_TIMEOUT_MS, true);
                if (pb != null) {
                    if (pb.source == AiDeckPlaybook.PlaybookSource.LLM_SYNTHESIZED) anyLlm = true;
                    summaries.add(deckPath.getFileName() + ": " + pb.toShortStatusSummary());
                }
            }
            final boolean okLlm = anyLlm;
            final String msg = summaries.isEmpty()
                    ? "Deck analysis failed."
                    : ((okLlm ? "Playbook Ready (Cached) — " : "Static Playbook (LLM offline) — ") + String.join(" | ", summaries));
            Platform.runLater(() -> {
                llmAnalyzeBtn.setDisable(false);
                startButton.setDisable(false);
                updateDeckSummary(p1DeckCombo.getValue(), p1SummaryLabel);
                updateDeckSummary(p2DeckCombo.getValue(), p2SummaryLabel);
                statusLabel.setStyle((okLlm ? "-fx-text-fill: #3fb950;" : "-fx-text-fill: #d29922;") + " -fx-font-size: 12px;");
                statusLabel.setText(msg);
            });
        }, "OfflineLauncher-ManualAnalyze");
        t.setDaemon(true);
        t.start();
    }

    private void launchMatchNow(Path d1, Path d2) {
        try {
            Files.createDirectories(Path.of("offline", "logs"));
            // Start portOffset at 1 (never 0, because Open!batoru treats portOffset==0 as replay in Game.isActiveGame())
            int portOffset = 1 + ((matchCounter++) % 10);
            int gameId = 90000 + matchCounter;
            long seed = System.currentTimeMillis();

            String p1Name = p1NameField.getText().trim().isEmpty() ? "Player 1" : p1NameField.getText().trim();
            String p2Name = p2NameField.getText().trim().isEmpty() ? "Player 2" : p2NameField.getText().trim();
            String format = formatCombo.getValue();
            String starting = startingCombo.getValue();
            int roomFlags = 1
                    | (allowUnreleasedCheck.isSelected() ? 2 : 0)
                    | (allowRestrictedCheck.isSelected() ? 4 : 0);

            int formatId = "ALL_STAR".equals(format) ? 0 : ("KEY".equals(format) ? 1 : 2);
            activeServer = new OfflineServerMain();
            activeServer.startSession(d1, d2, starting, portOffset, seed, p1Name, p2Name, gameId, formatId);

            boolean vsAi = isVsAiMode();
            boolean aiVsAi = isAiVsAiMode();
            boolean p1Ai = aiVsAi;
            boolean p2Ai = vsAi || aiVsAi;
            boolean hideAi = p2Ai && hideAiWindowCheck.isSelected();
            String aiDiff = aiDifficultyCombo.getValue() != null ? aiDifficultyCombo.getValue() : "NORMAL";

            Rectangle2D bounds = Screen.getPrimary().getVisualBounds();
            double halfW = Math.floor(bounds.getWidth() / 2.0);
            double fullH = Math.floor(bounds.getHeight());
            boolean arrange = sideBySideCheck.isSelected();

            Double p1X, p1Y, p1W, p1H;
            if (hideAi) {
                // Single-window VS AI / AI vs AI: open Player 1 centered at 85% of screen
                p1W = Math.floor(bounds.getWidth() * 0.85);
                p1H = Math.floor(bounds.getHeight() * 0.88);
                p1X = Math.floor(bounds.getMinX() + (bounds.getWidth() - p1W) / 2.0);
                p1Y = Math.floor(bounds.getMinY() + (bounds.getHeight() - p1H) / 2.0);
            } else {
                p1X = arrange ? bounds.getMinX() : null;
                p1Y = arrange ? bounds.getMinY() : null;
                p1W = arrange ? halfW : null;
                p1H = arrange ? fullH : null;
            }

            p1Process = spawnClient(
                    "HOST", p1Name, p2Name, GameSession.HOST_KEY,
                    portOffset, gameId, format, starting, roomFlags,
                    "offline/logs/lastgame_p1.log",
                    p1X, p1Y, p1W, p1H,
                    p1Ai, aiDiff, false, d1.toString()
            );

            p2Process = spawnClient(
                    "GUEST", p2Name, p1Name, GameSession.GUEST_KEY,
                    portOffset, gameId, format, starting, roomFlags,
                    "offline/logs/lastgame_p2.log",
                    arrange && !hideAi ? (bounds.getMinX() + halfW) : null,
                    arrange && !hideAi ? bounds.getMinY() : null,
                    arrange && !hideAi ? halfW : null,
                    arrange && !hideAi ? fullH : null,
                    p2Ai, aiDiff, hideAi, d2.toString()
            );

            stopButton.setDisable(false);
            String modeTag = aiVsAi ? ("AI vs AI [" + aiDiff + "]")
                    : (vsAi ? ("VS AI [" + aiDiff + "]") : "2-Side Solo");
            statusLabel.setText("Match #" + gameId + " (" + modeTag + ") running on 127.0.0.1:"
                    + (OfflineConfig.PORT_GAME_BASE + portOffset)
                    + " (" + d1.getFileName() + " vs " + d2.getFileName() + ")");
            statusLabel.setStyle("-fx-text-fill: #3fb950; -fx-font-size: 12px;");

            // Monitor process exit (in single-window VS AI, closing Player 1 cleans up hidden AI & server automatically!)
            final boolean autoCloseOnP1Exit = hideAi;
            Thread watcher = new Thread(() -> {
                try {
                    if (p1Process != null) p1Process.waitFor();
                    if (!autoCloseOnP1Exit && p2Process != null) p2Process.waitFor();
                } catch (InterruptedException ignored) {}
                Platform.runLater(() -> {
                    if (activeServer != null) {
                        statusLabel.setText(autoCloseOnP1Exit
                                ? "Game window closed. Hidden AI & local server stopped cleanly."
                                : "Both game windows closed. Ready for next match.");
                        statusLabel.setStyle("-fx-text-fill: #79c0ff; -fx-font-size: 12px;");
                        stopActiveMatch();
                    }
                });
            }, "OfflineLauncher-Watcher");
            watcher.setDaemon(true);
            watcher.start();

        } catch (Exception ex) {
            ex.printStackTrace();
            showError("Failed to start offline match: " + ex.getMessage());
            stopActiveMatch();
        }
    }

    private boolean isVsAiMode() {
        return MODE_VS_AI.equals(modeCombo.getValue());
    }

    private boolean isAiVsAiMode() {
        return MODE_AI_VS_AI.equals(modeCombo.getValue());
    }

    private boolean isLlmHybridSelected() {
        return ENGINE_LLM_HYBRID.equals(aiEngineCombo.getValue());
    }

    private void applyLlmPreset(String preset) {
        if (PRESET_OLLAMA.equals(preset)) {
            llmEndpointField.setText("http://localhost:11434/v1/chat/completions");
            llmModelCombo.setItems(FXCollections.observableArrayList("qwen3:4b", "qwen2.5:3b", "gemma3:4b", "qwen2.5:7b"));
            llmModelCombo.setValue(OfflineConfig.DEFAULT_LLM_MODEL);
            llmApiKeyField.setPromptText("Optional for Ollama");
        } else if (PRESET_GEMINI.equals(preset)) {
            llmEndpointField.setText("https://generativelanguage.googleapis.com/v1beta/openai/chat/completions");
            llmModelCombo.setItems(FXCollections.observableArrayList("gemini-2.5-flash", "gemini-2.0-flash"));
            llmModelCombo.setValue("gemini-2.5-flash");
            llmApiKeyField.setPromptText("Gemini API Key");
        } else if (PRESET_NVIDIA.equals(preset)) {
            llmEndpointField.setText("https://integrate.api.nvidia.com/v1/chat/completions");
            llmModelCombo.setItems(FXCollections.observableArrayList(
                    "qwen/qwen4-35b-a3b",
                    "meta/llama-3.3-70b-instruct",
                    "qwen/qwen2.5-72b-instruct",
                    "nvidia/llama-3.1-nemotron-70b-instruct",
                    "mistralai/mistral-small-24b-instruct"));
            llmModelCombo.setValue("qwen/qwen4-35b-a3b");
            llmApiKeyField.setPromptText("NVIDIA API Key (nvapi-...)");
        } else {
            llmEndpointField.setText("https://api.openai.com/v1/chat/completions");
            llmModelCombo.setItems(FXCollections.observableArrayList("gpt-4o-mini", "gpt-4.1-mini"));
            llmModelCombo.setValue("gpt-4o-mini");
            llmApiKeyField.setPromptText("API Key");
        }
    }

    private String getSelectedLlmModel() {
        String editorText = llmModelCombo.getEditor() != null ? llmModelCombo.getEditor().getText() : null;
        String val = (editorText != null && !editorText.trim().isEmpty()) ? editorText.trim() : llmModelCombo.getValue();
        return (val != null && !val.trim().isEmpty()) ? val.trim() : OfflineConfig.DEFAULT_LLM_MODEL;
    }

    public enum LlmStatus {
        OK, UNREACHABLE, MODEL_MISSING, MISSING_API_KEY
    }

    public static final class LlmCheckResult {
        public final LlmStatus status;
        public final String message;
        public final List<String> installedModels;

        public LlmCheckResult(LlmStatus status, String message, List<String> installedModels) {
            this.status = status;
            this.message = message;
            this.installedModels = installedModels;
        }
    }

    public static LlmCheckResult checkLlmAvailability(String endpoint, String model, String apiKey, boolean quickCloudCheck) {
        String ep = (endpoint == null || endpoint.trim().isEmpty()) ? OfflineConfig.DEFAULT_LLM_ENDPOINT : endpoint.trim();
        String mod = (model == null || model.trim().isEmpty()) ? OfflineConfig.DEFAULT_LLM_MODEL : model.trim();
        String key = (apiKey == null) ? "" : apiKey.trim();

        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(2))
                    .build();
            if (LlmDecisionProvider.isOllamaEndpoint(ep)) {
                String tagsUrl = LlmDecisionProvider.deriveOllamaTagsUrl(ep);
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(tagsUrl))
                        .timeout(Duration.ofSeconds(3))
                        .GET()
                        .build();
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    List<String> installed = LlmDecisionProvider.parseOllamaTagsModels(resp.body());
                    if (installed.isEmpty()) {
                        return new LlmCheckResult(LlmStatus.MODEL_MISSING,
                                "Ollama is running, but no models are installed. Run: ollama pull " + mod, installed);
                    }
                    boolean hasChosen = installed.contains(mod) || installed.contains(mod + ":latest");
                    if (!hasChosen) {
                        return new LlmCheckResult(LlmStatus.MODEL_MISSING,
                                "Ollama is running, but model '" + mod + "' is not installed. Run: ollama pull " + mod, installed);
                    }
                    return new LlmCheckResult(LlmStatus.OK,
                            "Ollama OK — " + installed.size() + " model(s) installed (" + mod + " ready!)", installed);
                }
                return new LlmCheckResult(LlmStatus.UNREACHABLE,
                        "Ollama returned HTTP " + resp.statusCode() + " at " + tagsUrl, List.of());
            } else {
                if (key.isEmpty()) {
                    return new LlmCheckResult(LlmStatus.MISSING_API_KEY,
                            "Please enter an API Key for " + ep, List.of());
                }
                if (quickCloudCheck) {
                    return new LlmCheckResult(LlmStatus.OK, "Cloud LLM configured (" + mod + ")", List.of());
                }
                List<String> cloudModels = fetchCloudModels(client, ep, key);
                String body = LlmDecisionProvider.buildChatCompletionRequestJson(
                        ep, mod, "Reply ONLY JSON: {\"choice\":0,\"stance\":\"TEMPO_PRESSURE\",\"plan\":\"ok\",\"reason\":\"ok\"}", "OPTIONS:\n0: OK");
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(ep))
                        .timeout(Duration.ofSeconds(8))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + key)
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build();
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    String msg = cloudModels.isEmpty()
                            ? ("Cloud LLM OK (" + mod + ")")
                            : ("Cloud LLM OK — " + cloudModels.size() + " model(s) loaded (" + mod + " ready!)");
                    return new LlmCheckResult(LlmStatus.OK, msg, cloudModels);
                }
                if (resp.statusCode() == 404 && !cloudModels.isEmpty()) {
                    return new LlmCheckResult(LlmStatus.MODEL_MISSING,
                            "Model '" + mod + "' returned 404 — loaded " + cloudModels.size() + " available model(s) into dropdown.", cloudModels);
                }
                return new LlmCheckResult(LlmStatus.UNREACHABLE,
                        "Cloud LLM returned HTTP " + resp.statusCode(), cloudModels);
            }
        } catch (Exception ex) {
            if (LlmDecisionProvider.isOllamaEndpoint(ep)) {
                return new LlmCheckResult(LlmStatus.UNREACHABLE,
                        "Cannot connect to Ollama. Please start Ollama (or run: ollama pull " + mod + ").", List.of());
            }
            return new LlmCheckResult(LlmStatus.UNREACHABLE,
                    "Connection failed: " + ex.getClass().getSimpleName(), List.of());
        }
    }

    private static List<String> fetchCloudModels(HttpClient client, String endpoint, String apiKey) {
        try {
            String modelsUrl = offline.ai.LlmPromptAndProtocol.deriveModelsUrl(endpoint);
            if (modelsUrl.isEmpty()) return List.of();
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(modelsUrl))
                    .timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer " + apiKey)
                    .GET()
                    .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                return offline.ai.LlmPromptAndProtocol.parseOpenAiModelsList(resp.body());
            }
        } catch (Exception ignored) {}
        return List.of();
    }

    private void testLlmConnection() {
        final String endpoint = llmEndpointField.getText().trim();
        final String model = getSelectedLlmModel();
        final String apiKey = llmApiKeyField.getText().trim();
        llmTestBtn.setDisable(true);
        statusLabel.setStyle("-fx-text-fill: #79c0ff; -fx-font-size: 12px;");
        statusLabel.setText("Testing LLM endpoint...");

        Thread t = new Thread(() -> {
            LlmCheckResult res = checkLlmAvailability(endpoint, model, apiKey, false);
            Platform.runLater(() -> {
                llmTestBtn.setDisable(false);
                if (!res.installedModels.isEmpty()) {
                    List<String> merged = new ArrayList<>(res.installedModels);
                    if (LlmDecisionProvider.isOllamaEndpoint(endpoint)) {
                        for (String rec : Arrays.asList("qwen3:4b", "qwen2.5:3b", "gemma3:4b", "qwen2.5:7b")) {
                            if (!merged.contains(rec)) merged.add(rec);
                        }
                    }
                    llmModelCombo.setItems(FXCollections.observableArrayList(merged));
                    if (merged.contains(model)) {
                        llmModelCombo.setValue(model);
                    } else {
                        llmModelCombo.setValue(merged.get(0));
                    }
                }
                if (res.status == LlmStatus.OK) {
                    statusLabel.setStyle("-fx-text-fill: #3fb950; -fx-font-size: 12px;");
                } else if (res.status == LlmStatus.MODEL_MISSING || res.status == LlmStatus.MISSING_API_KEY) {
                    statusLabel.setStyle("-fx-text-fill: #d29922; -fx-font-size: 12px;");
                } else {
                    statusLabel.setStyle("-fx-text-fill: #f85149; -fx-font-size: 12px;");
                }
                statusLabel.setText(res.message);
            });
        }, "Ollama-Detect-Thread");
        t.setDaemon(true);
        t.start();
    }

    private void updateModeUi() {
        boolean vsAi = isVsAiMode();
        boolean aiVsAi = isAiVsAiMode();
        boolean usesAi = vsAi || aiVsAi;
        boolean showLlm = usesAi && isLlmHybridSelected();
        aiDifficultyCombo.setDisable(!usesAi);
        aiEngineCombo.setDisable(!usesAi);
        hideAiWindowCheck.setDisable(!usesAi);
        sideBySideCheck.setDisable(usesAi && hideAiWindowCheck.isSelected());
        llmGrid.setVisible(showLlm);
        llmGrid.setManaged(showLlm);
        if (showLlm && !llmAutoCheckedOnShow) {
            llmAutoCheckedOnShow = true;
            final String ep = llmEndpointField.getText().trim();
            final String mod = getSelectedLlmModel();
            final String key = llmApiKeyField.getText().trim();
            Thread autoCheck = new Thread(() -> {
                LlmCheckResult res = checkLlmAvailability(ep, mod, key, true);
                Platform.runLater(() -> {
                    if (isLlmHybridSelected() && cardsReady) {
                        statusLabel.setStyle(res.status == LlmStatus.OK
                                ? "-fx-text-fill: #3fb950; -fx-font-size: 12px;"
                                : "-fx-text-fill: #f85149; -fx-font-size: 12px;");
                        statusLabel.setText(res.message);
                    }
                });
            }, "Ollama-AutoCheck-Thread");
            autoCheck.setDaemon(true);
            autoCheck.start();
        } else if (!showLlm) {
            llmAutoCheckedOnShow = false;
        }
        if (cardsReady) {
            updateDeckSummary(p1DeckCombo.getValue(), p1SummaryLabel);
            updateDeckSummary(p2DeckCombo.getValue(), p2SummaryLabel);
        }

        if (aiVsAi) {
            p1RoleLabel.setText("AI 1 (HOST - ซ้าย):");
            p2RoleLabel.setText("AI 2 (GUEST - ขวา):");
            hideAiWindowCheck.setText("Single Window (Hide AI 2)");
            startButton.setText("Start AI vs AI Match");
        } else if (vsAi) {
            p1RoleLabel.setText("Player (You - HOST):");
            p2RoleLabel.setText("AI Opponent (GUEST):");
            hideAiWindowCheck.setText("Hide AI Window");
            if ("Player 2".equals(p2NameField.getText().trim())) {
                p2NameField.setText("AI (" + aiDifficultyCombo.getValue() + ")");
            }
            startButton.setText("Start VS AI Match");
        } else {
            p1RoleLabel.setText("Player 1 (HOST - ซ้าย):");
            p2RoleLabel.setText("Player 2 (GUEST - ขวา):");
            hideAiWindowCheck.setText("Hide AI Window");
            if (p2NameField.getText().trim().startsWith("AI")) {
                p2NameField.setText("Player 2");
            }
            startButton.setText("Start Offline 2P Match");
        }
    }

    private Process spawnClient(
            String role, String myName, String opName, String keyHash,
            int portOffset, int gameId, String format, String starting, int roomFlags,
            String logFile, Double winX, Double winY, Double winW, Double winH,
            boolean aiEnabled, String aiDifficulty, boolean aiHideWindow, String aiDeckPath) throws Exception {

        String javaExe = Path.of("jdk", "bin", "java.exe").toAbsolutePath().toString();
        String jfxLib = "./jdk/jfx/lib";
        String agentJar = "offline/build/offline-agent.jar";

        List<String> cmd = new ArrayList<>();
        cmd.add(javaExe);
        cmd.add("-Dprism.forceGPU=true");
        cmd.add("-Dprism.dirtyopts=false");
        cmd.add("--module-path");
        cmd.add(jfxLib);
        cmd.add("--add-modules");
        cmd.add("javafx.swing,javafx.web,java.compiler,java.desktop,java.instrument,java.net.http");
        cmd.add("--add-exports");
        cmd.add("java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED");
        cmd.add("-Dfile.encoding=UTF-8");
        cmd.add("-Dsun.stdout.encoding=UTF-8");
        cmd.add("-Dsun.stderr.encoding=UTF-8");
        cmd.add("-javaagent:" + agentJar);
        cmd.add("-D" + OfflineConfig.PROP_ENABLED + "=true");
        cmd.add("-D" + OfflineConfig.PROP_HOST + "=127.0.0.1");
        cmd.add("-D" + OfflineConfig.PROP_AUTOSTART + "=true");
        cmd.add("-D" + OfflineConfig.PROP_ROLE + "=" + role);
        cmd.add("-D" + OfflineConfig.PROP_USERNAME + "=" + myName);
        cmd.add("-D" + OfflineConfig.PROP_OPPONENT + "=" + opName);
        cmd.add("-D" + OfflineConfig.PROP_KEYHASH + "=" + keyHash);
        cmd.add("-D" + OfflineConfig.PROP_PORT_OFFSET + "=" + portOffset);
        cmd.add("-D" + OfflineConfig.PROP_GAME_ID + "=" + gameId);
        cmd.add("-D" + OfflineConfig.PROP_FORMAT + "=" + format);
        cmd.add("-D" + OfflineConfig.PROP_STARTING_PLAYER + "=" + starting);
        cmd.add("-D" + OfflineConfig.PROP_ROOM_FLAGS + "=" + roomFlags);
        cmd.add("-D" + OfflineConfig.PROP_LOG_FILE + "=" + logFile);
        if (winX != null) cmd.add("-D" + OfflineConfig.PROP_WIN_X + "=" + winX);
        if (winY != null) cmd.add("-D" + OfflineConfig.PROP_WIN_Y + "=" + winY);
        if (winW != null) cmd.add("-D" + OfflineConfig.PROP_WIN_W + "=" + winW);
        if (winH != null) cmd.add("-D" + OfflineConfig.PROP_WIN_H + "=" + winH);
        if (aiEnabled) {
            boolean useLlm = isLlmHybridSelected();
            cmd.add("-D" + OfflineConfig.PROP_AI_ENABLED + "=true");
            cmd.add("-D" + OfflineConfig.PROP_AI_ENGINE + "=" + (useLlm ? "LLM_HYBRID" : "HEURISTIC"));
            cmd.add("-D" + OfflineConfig.PROP_AI_DIFFICULTY + "=" + (aiDifficulty != null ? aiDifficulty : "NORMAL"));
            cmd.add("-D" + OfflineConfig.PROP_AI_HIDE_WINDOW + "=" + aiHideWindow);
            cmd.add("-D" + OfflineConfig.PROP_AI_DELAY_MS + "=1200");
            if (aiDeckPath != null && !aiDeckPath.trim().isEmpty()) {
                cmd.add("-D" + OfflineConfig.PROP_AI_DECK_PATH + "=" + aiDeckPath.trim());
            }
            if (useLlm) {
                cmd.add("-D" + OfflineConfig.PROP_LLM_ENDPOINT + "=" + llmEndpointField.getText().trim());
                cmd.add("-D" + OfflineConfig.PROP_LLM_MODEL + "=" + getSelectedLlmModel());
                if (!llmApiKeyField.getText().trim().isEmpty()) {
                    cmd.add("-D" + OfflineConfig.PROP_LLM_API_KEY + "=" + llmApiKeyField.getText().trim());
                }
                cmd.add("-D" + OfflineConfig.PROP_LLM_TIMEOUT_MS + "=" + OfflineConfig.DEFAULT_LLM_TIMEOUT_MS);
            }
        }
        cmd.add("-jar");
        cmd.add("OpenBatoru.jar");

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        pb.redirectOutput(Path.of("offline", "logs", "stdout_" + role.toLowerCase() + ".log").toFile());
        return pb.start();
    }

    private void stopActiveMatch() {
        if (p1Process != null && p1Process.isAlive()) {
            p1Process.destroy();
        }
        if (p2Process != null && p2Process.isAlive()) {
            p2Process.destroy();
        }
        p1Process = null;
        p2Process = null;
        if (activeServer != null) {
            activeServer.stop();
            activeServer = null;
        }
        if (stopButton != null) {
            stopButton.setDisable(true);
        }
    }

    private void loadSavedConfig() {
        if (!Files.exists(CONFIG_PATH)) return;
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(CONFIG_PATH)) {
            props.load(in);
            if (props.containsKey("mode")) modeCombo.setValue(props.getProperty("mode"));
            if (props.containsKey("ai.difficulty")) aiDifficultyCombo.setValue(props.getProperty("ai.difficulty"));
            if (props.containsKey("ai.engine")) aiEngineCombo.setValue(props.getProperty("ai.engine"));
            if (props.containsKey("ai.hideWindow")) hideAiWindowCheck.setSelected(Boolean.parseBoolean(props.getProperty("ai.hideWindow")));
            if (props.containsKey("llm.preset")) {
                llmPresetCombo.setValue(props.getProperty("llm.preset"));
                applyLlmPreset(llmPresetCombo.getValue());
            }
            if (props.containsKey("llm.endpoint")) llmEndpointField.setText(props.getProperty("llm.endpoint"));
            if (props.containsKey("llm.model")) llmModelCombo.setValue(props.getProperty("llm.model"));
            if (props.containsKey("llm.apiKey")) llmApiKeyField.setText(props.getProperty("llm.apiKey"));
            if (props.containsKey("p1.deck")) p1DeckCombo.setValue(props.getProperty("p1.deck"));
            if (props.containsKey("p2.deck")) p2DeckCombo.setValue(props.getProperty("p2.deck"));
            if (props.containsKey("p1.name")) p1NameField.setText(props.getProperty("p1.name"));
            if (props.containsKey("p2.name")) p2NameField.setText(props.getProperty("p2.name"));
            if (props.containsKey("format")) formatCombo.setValue(props.getProperty("format"));
            if (props.containsKey("starting")) startingCombo.setValue(props.getProperty("starting"));
            if (props.containsKey("allowRestricted")) allowRestrictedCheck.setSelected(Boolean.parseBoolean(props.getProperty("allowRestricted")));
            if (props.containsKey("allowUnreleased")) allowUnreleasedCheck.setSelected(Boolean.parseBoolean(props.getProperty("allowUnreleased")));
            if (props.containsKey("sideBySide")) sideBySideCheck.setSelected(Boolean.parseBoolean(props.getProperty("sideBySide")));
        } catch (Exception ignored) {}
    }

    private void saveConfig() {
        Properties props = new Properties();
        props.setProperty("mode", modeCombo.getValue());
        props.setProperty("ai.difficulty", aiDifficultyCombo.getValue());
        props.setProperty("ai.engine", aiEngineCombo.getValue());
        props.setProperty("ai.hideWindow", String.valueOf(hideAiWindowCheck.isSelected()));
        props.setProperty("llm.preset", llmPresetCombo.getValue());
        props.setProperty("llm.endpoint", llmEndpointField.getText().trim());
        props.setProperty("llm.model", getSelectedLlmModel());
        if (!llmApiKeyField.getText().trim().isEmpty()) {
            props.setProperty("llm.apiKey", llmApiKeyField.getText().trim());
        }
        if (p1DeckCombo.getValue() != null) props.setProperty("p1.deck", p1DeckCombo.getValue());
        if (p2DeckCombo.getValue() != null) props.setProperty("p2.deck", p2DeckCombo.getValue());
        props.setProperty("p1.name", p1NameField.getText());
        props.setProperty("p2.name", p2NameField.getText());
        props.setProperty("format", formatCombo.getValue());
        props.setProperty("starting", startingCombo.getValue());
        props.setProperty("allowRestricted", String.valueOf(allowRestrictedCheck.isSelected()));
        props.setProperty("allowUnreleased", String.valueOf(allowUnreleasedCheck.isSelected()));
        props.setProperty("sideBySide", String.valueOf(sideBySideCheck.isSelected()));
        try {
            Files.createDirectories(CONFIG_PATH.getParent());
            try (OutputStream out = Files.newOutputStream(CONFIG_PATH)) {
                props.store(out, "Open!batoru Offline 2P Launcher Config");
            }
        } catch (Exception ignored) {}
    }

    private static Label styledLabel(String text) {
        Label l = new Label(text);
        l.setStyle("-fx-text-fill: #c9d1d9; -fx-font-weight: bold;");
        return l;
    }

    private static Label summaryLabel(String text) {
        Label l = new Label(text);
        l.setStyle("-fx-text-fill: #8b949e; -fx-font-size: 11px;");
        return l;
    }

    private static TextField styledTextField(String def) {
        TextField tf = new TextField(def);
        tf.setStyle("-fx-background-color: #161b22; -fx-text-fill: #e6edf3; -fx-border-color: #30363d; -fx-border-radius: 4;");
        return tf;
    }

    private static Button styledSmallButton(String text) {
        Button b = new Button(text);
        b.setStyle("-fx-background-color: #30363d; -fx-text-fill: #e6edf3; -fx-background-radius: 4;");
        return b;
    }

    private static CheckBox styledCheckBox(String text, boolean selected) {
        CheckBox cb = new CheckBox(text);
        cb.setSelected(selected);
        cb.setStyle("-fx-text-fill: #c9d1d9;");
        return cb;
    }

    private static void showError(String msg) {
        Alert a = new Alert(Alert.AlertType.ERROR, msg);
        a.setHeaderText("Offline Launcher Error");
        a.showAndWait();
    }

    public static void main(String[] args) {
        launch(args);
    }
}
