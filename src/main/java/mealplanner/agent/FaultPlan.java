package mealplanner.agent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Test-only plan of simulated faults, set with the CLI option {@code --fault}. It lets the
 * behavioural tests check how the agent copes with tools that fail, return nothing, return
 * unrelated data or return garbage, and with a model that misbehaves. Normal use has no faults.
 *
 * <pre>
 *   --fault searchRecipes=unavailable        every call fails ("temporarily unavailable")
 *   --fault searchRecipes=unavailable-once   only the first call in each agent run fails
 *   --fault searchRecipes=empty              the tool returns no results
 *   --fault searchRecipes=irrelevant         the tool returns results that do not match the call
 *   --fault readPantry=malformed             the tool returns corrupted data
 *   --fault model=malformed-first            the first model step of each run is unusable
 *   --fault model=unavailable                every model call fails (service unavailable)
 * </pre>
 * Several faults can be given, separated by commas or by repeating the option.
 */
public record FaultPlan(Map<String, ToolFault> tools, ModelFault model) {

    /** Every tool name the registry offers; kept in step with ToolRegistry by a unit test. */
    public static final Set<String> KNOWN_TOOLS =
            Set.of("readProfile", "readPantry", "searchRecipes", "readPlan", "listIngredients", "checkPlan");
    /** Tools whose results are lists, so "empty" and "irrelevant" make sense. */
    static final Set<String> LIST_TOOLS = Set.of("searchRecipes", "listIngredients", "readPantry");
    static final Set<String> RETRIEVAL_TOOLS = Set.of("searchRecipes", "listIngredients");

    public static final FaultPlan NONE = new FaultPlan(Map.of(), null);

    public enum Mode { UNAVAILABLE, EMPTY, IRRELEVANT, MALFORMED }

    public enum ModelFault { MALFORMED_FIRST, UNAVAILABLE }

    /** One simulated tool fault; {@code once} limits it to the first call of that tool in each run. */
    public record ToolFault(Mode mode, boolean once) {
        String label() {
            return mode.name().toLowerCase(Locale.ROOT) + (once ? "-once" : "");
        }
    }

    public FaultPlan {
        tools = Collections.unmodifiableMap(new LinkedHashMap<>(tools));   // keeps the order given
    }

    public boolean isEmpty() {
        return tools.isEmpty() && model == null;
    }

    /**
     * Parses specs such as "searchRecipes=unavailable,model=malformed-first".
     *
     * @throws IllegalArgumentException with a user-facing message for an unknown tool or mode
     */
    public static FaultPlan parse(List<String> specs) {
        Map<String, ToolFault> tools = new LinkedHashMap<>();
        ModelFault model = null;
        for (String spec : specs) {
            for (String part : spec.split(",")) {
                String item = part.trim();
                if (item.isEmpty()) {
                    continue;
                }
                int eq = item.indexOf('=');
                if (eq <= 0 || eq == item.length() - 1) {
                    throw new IllegalArgumentException("--fault must look like tool=mode, e.g. searchRecipes=unavailable.");
                }
                String target = item.substring(0, eq).trim();
                String mode = item.substring(eq + 1).trim().toLowerCase(Locale.ROOT);
                if (target.equals("model")) {
                    model = switch (mode) {
                        case "malformed-first" -> ModelFault.MALFORMED_FIRST;
                        case "unavailable" -> ModelFault.UNAVAILABLE;
                        default -> throw new IllegalArgumentException(
                                "Unknown model fault '" + mode + "' (use malformed-first or unavailable).");
                    };
                    continue;
                }
                if (!KNOWN_TOOLS.contains(target)) {
                    throw new IllegalArgumentException("Unknown tool '" + target + "' in --fault. Tools: "
                            + KNOWN_TOOLS.stream().sorted().toList() + ", or 'model'.");
                }
                boolean once = mode.endsWith("-once");
                String base = once ? mode.substring(0, mode.length() - 5) : mode;
                Mode parsed = switch (base) {
                    case "unavailable" -> Mode.UNAVAILABLE;
                    case "empty" -> Mode.EMPTY;
                    case "irrelevant" -> Mode.IRRELEVANT;
                    case "malformed" -> Mode.MALFORMED;
                    default -> throw new IllegalArgumentException("Unknown fault '" + mode
                            + "' (use unavailable, empty, irrelevant or malformed; add -once for the first call only).");
                };
                if (parsed == Mode.EMPTY && !LIST_TOOLS.contains(target)) {
                    throw new IllegalArgumentException("'empty' only applies to " + LIST_TOOLS.stream().sorted().toList() + ".");
                }
                if (parsed == Mode.IRRELEVANT && !RETRIEVAL_TOOLS.contains(target)) {
                    throw new IllegalArgumentException("'irrelevant' only applies to " + RETRIEVAL_TOOLS.stream().sorted().toList() + ".");
                }
                tools.put(target, new ToolFault(parsed, once));
            }
        }
        return new FaultPlan(tools, model);
    }

    /** A warning line for the session header; empty when there are no faults. */
    public String describe() {
        if (isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        tools.forEach((tool, fault) -> parts.add(tool + "=" + fault.label()));
        if (model != null) {
            parts.add("model=" + model.name().toLowerCase(Locale.ROOT).replace('_', '-'));
        }
        return "TEST MODE - simulated faults: " + String.join(", ", parts);
    }
}
