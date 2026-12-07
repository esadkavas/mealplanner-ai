package mealplanner.app;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.awt.GraphicsEnvironment;

import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;

import mealplanner.agent.FaultPlan;
import mealplanner.eval.EvalMain;
import mealplanner.llm.ConnectionCheck;
import mealplanner.llm.GeminiAdapter;
import mealplanner.llm.LoggingLLMClient;
import mealplanner.persistence.StorageException;
import mealplanner.ui.cli.PlannerCLI;
import mealplanner.ui.gui.PlannerGUI;

/**
 * Entry point.
 * <pre>
 *   java -jar mealplanner.jar            Swing GUI (default)
 *   java -jar mealplanner.jar gui        Swing GUI
 *   java -jar mealplanner.jar cli        interactive command-line session
 *   java -jar mealplanner.jar cli --script FILE   run the commands in FILE ("-" = standard input)
 *   add "--json" to print one JSON object per command (for scripts and tests)
 *   add "--fault tool=mode" to simulate failing tools or model (behavioural testing only)
 *   java -jar mealplanner.jar llm-check  live test of the Gemini connection
 *   add "--data DIR" to use another data directory
 * </pre>
 */
public final class Main {

    private Main() {
    }

    public static void main(String[] args) {
        if (args.length == 1 && "--eval-session".equals(args[0])) {
            System.exit(EvalMain.run());
        }
        String mode = null;
        Path dataDir = null;
        String script = null;
        boolean json = false;
        java.util.List<String> faultSpecs = new java.util.ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if ("--data".equals(args[i]) && i + 1 < args.length) {
                dataDir = Path.of(args[++i]).toAbsolutePath();
            } else if ("--script".equals(args[i]) && i + 1 < args.length) {
                script = args[++i];
            } else if ("--json".equals(args[i])) {
                json = true;
            } else if ("--fault".equals(args[i]) && i + 1 < args.length) {
                faultSpecs.add(args[++i]);
            } else if (args[i].equals("-h") || args[i].equals("--help") || args[i].equals("help")) {
                mode = "help";
            } else {
                mode = args[i].toLowerCase(java.util.Locale.ROOT);
            }
        }
        if (mode == null) {
            mode = script != null ? "cli" : "gui";
        }
        if ((script != null || json || !faultSpecs.isEmpty()) && !mode.equals("cli")) {
            System.err.println("--script, --json and --fault only work with the cli mode.\n" + usage());
            System.exit(2);
        }
        AppConfig config = AppConfig.load(Path.of("").toAbsolutePath(), System.getenv());
        if (dataDir != null) {
            config = config.withDataDir(dataDir);
        }
        switch (mode) {
            case "cli" -> {
                FaultPlan faults;
                try {
                    faults = FaultPlan.parse(faultSpecs);
                } catch (IllegalArgumentException e) {
                    System.err.println(e.getMessage());
                    System.exit(2);
                    return;
                }
                System.exit(runCli(config, script, json, faults));
            }
            case "gui" -> runGui(config);
            case "llm-check" -> System.exit(runCheck(config));
            case "help" -> System.out.println(usage());
            default -> {
                System.err.println("Unknown mode '" + mode + "'.\n" + usage());
                System.exit(2);
            }
        }
    }

    private static String usage() {
        return """
                Usage: java -jar build/libs/mealplanner.jar [gui|cli|llm-check] [--data DIR] [--script FILE]
                  --eval-session  start a headless KUMA JSON-line session
                  gui        open the desktop window (default)
                  cli        start the interactive command-line session (commands can also be piped in)
                  cli --script FILE
                             run the commands in FILE, one per line ('#' starts a comment);
                             use "-" for standard input. Exit code 0 = all commands succeeded,
                             1 = at least one command failed, 2 = the file could not be read
                  --json     (cli only) print one JSON object per command: result, errors, the AI
                             agent's steps and saved-data counts; used by scripts and tests
                  --fault tool=mode
                             (cli only, testing) simulate faults: a tool (searchRecipes, listIngredients,
                             readPantry, readProfile, readPlan, checkPlan) set to unavailable[-once],
                             empty, irrelevant or malformed; or model=malformed-first / model=unavailable
                  llm-check  test the Gemini connection with your local .env key""";
    }

    private static int runCli(AppConfig config, String script, boolean json, FaultPlan faults) {
        try (AppContext context = AppContext.start(config, faults)) {
            PlannerCLI cli = new PlannerCLI(context).json(json);
            if (!faults.isEmpty()) {
                cli.sessionNote(faults.describe());
            }
            if (script != null) {
                return cli.runScriptFile(script, System.in, System.out);
            }
            BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            cli.run(in, System.out);
            return 0;
        } catch (StorageException e) {
            System.err.println("Cannot start: " + e.getMessage());
            return 1;
        }
    }

    private static void runGui(AppConfig config) {
        if (GraphicsEnvironment.isHeadless()) {
            System.err.println("No graphical display is available. Use 'cli' instead.");
            System.exit(1);
        }
        try {
            AppContext context = AppContext.start(config);
            Runtime.getRuntime().addShutdownHook(new Thread(context::close));
            SwingUtilities.invokeLater(() -> new PlannerGUI(context).show());
        } catch (StorageException e) {
            JOptionPane.showMessageDialog(null, e.getMessage(), "MealPlanner cannot start", JOptionPane.ERROR_MESSAGE);
            System.exit(1);
        }
    }

    private static int runCheck(AppConfig config) {
        String problem = config.aiProblem();
        if (problem != null) {
            System.out.println(problem);
            return 1;
        }
        System.out.println("Checking " + config.geminiModel() + " (3 small requests, up to "
                + config.totalTimeout().toSeconds() + " seconds)...");
        LoggingLLMClient client = new LoggingLLMClient(new GeminiAdapter(config.geminiApiKey(), config.geminiModel(),
                config.geminiBaseUrl(), config.callTimeout()), config.dataDir().resolve("logs").resolve("agent.log"));
        ConnectionCheck.Report report = ConnectionCheck.run(client, config.totalTimeout());
        report.lines().forEach(System.out::println);
        System.out.println(report.passed() ? "RESULT: PASSED - the AI features can be used."
                : "RESULT: FAILED - fix the problem above; deterministic features still work.");
        return report.passed() ? 0 : 1;
    }
}
