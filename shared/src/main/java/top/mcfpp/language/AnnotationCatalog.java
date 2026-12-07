package top.mcfpp.language;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** The compiler publishes registrations and signatures; both editor frontends resolve the same entries. */
public final class AnnotationCatalog {
    public enum Target { PARAMETER, FUNCTION, TEST_FUNCTION, DATA, NAMED_DATA, FIELD }
    public record Parameter(String name, String type, String values) {
        public String label() { return name + ": " + type; }
    }
    public record Entry(String namespace, String name, List<Target> targets, List<List<Parameter>> signatures,
                        String provider, String sourceFile, String sourceMember, boolean testOnly, boolean unique,
                        String parameterType, Integer sourceLine, Integer sourceColumn) {
        public boolean accepts(Target target) {
            return targets.contains(target) || target == Target.TEST_FUNCTION && targets.contains(Target.FUNCTION);
        }
        public String signature(String spelling, List<Parameter> parameters) {
            return "@" + spelling + parameters.stream().map(Parameter::label).collect(Collectors.joining(", ", "(", ")"));
        }
    }
    public record Import(String namespace, String name, String alias) {}

    private static final Gson JSON = new Gson();
    private static final Type ENTRIES = new TypeToken<List<Entry>>() {}.getType();
    private static final Pattern RESOURCE_KIND = Pattern.compile("[a-z0-9_]+(?:/[a-z0-9_]+)*");
    private static volatile List<Entry> builtins = loadBuiltins();

    private AnnotationCatalog() {}

    public static void reloadBuiltins() {
        builtins = loadBuiltins();
    }

    private static List<Entry> loadBuiltins() {
        try (var input = CompilerEditorResources.open("editor/annotations.json")) {
            if (input == null) throw new IllegalStateException("Compiler editor annotation catalog is missing");
            return read(new InputStreamReader(input, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    public static List<Entry> read(Reader input) {
        List<Entry> entries = JSON.fromJson(input, ENTRIES);
        return entries == null ? List.of() : entries.stream().filter(Objects::nonNull).toList();
    }

    public static List<Entry> readProjectModel(Reader input) {
        var model = JSON.fromJson(input, com.google.gson.JsonObject.class);
        if (model == null || !model.has("annotations")) return List.of();
        List<Entry> entries = JSON.fromJson(model.get("annotations"), ENTRIES);
        return entries == null ? List.of() : entries.stream().filter(Objects::nonNull).toList();
    }

    public static Map<String, Entry> visible(String namespace, List<Import> imports, List<Entry> project, boolean testSource) {
        var builtins = AnnotationCatalog.builtins;
        var result = new LinkedHashMap<String, Entry>();
        project.stream().filter(entry -> entry.namespace().equals(namespace)).forEach(entry -> result.putIfAbsent(entry.name(), entry));
        for (boolean wildcard : List.of(false, true)) for (var binding : imports) {
            if (wildcard != binding.name().equals("*")) continue;
            for (var entries : List.of(project, builtins)) for (var entry : entries) {
                if (!entry.targets().contains(Target.PARAMETER) && entry.namespace().equals(binding.namespace()) &&
                        (wildcard || entry.name().equals(binding.name()))) {
                    var visibleName = wildcard || binding.alias() == null ? entry.name() : binding.alias();
                    result.putIfAbsent(visibleName, entry);
                }
            }
        }
        builtins.stream().filter(entry -> !entry.testOnly() || testSource).forEach(entry -> result.putIfAbsent(entry.name(), entry));
        return result;
    }

    public static Map<String, Entry> forTarget(Map<String, Entry> visible, Set<Target> targets) {
        var result = new LinkedHashMap<String, Entry>();
        visible.forEach((name, entry) -> {
            if (targets.stream().anyMatch(entry::accepts)) result.put(name, entry);
        });
        if (targets.contains(Target.PARAMETER)) builtins.stream().filter(entry -> entry.accepts(Target.PARAMETER))
                .forEach(entry -> result.put(entry.name(), entry));
        return result;
    }

    public static Entry resolve(Map<String, Entry> visible, String name, Target target) {
        if (target == Target.PARAMETER) return builtins.stream().filter(entry -> entry.name().equals(name) && entry.accepts(target))
                .findFirst().orElse(null);
        return visible.get(name);
    }

    public static List<String> resourceKinds(Collection<String> vanilla, Collection<String> project) {
        var result = new TreeSet<>(List.of("effect", "function", "predicate", "advancement", "recipe", "loot_table",
                "item_modifier", "dimension", "block", "item", "entity_type", "sound_event", "texture", "model"));
        result.addAll(vanilla);
        result.addAll(project);
        return result.stream().filter(AnnotationCatalog::validResourceKind).toList();
    }

    static boolean validResourceKind(String value) { return RESOURCE_KIND.matcher(value).matches(); }
}
