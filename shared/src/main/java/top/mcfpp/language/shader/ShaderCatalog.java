package top.mcfpp.language.shader;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public final class ShaderCatalog {
    public record Shader(List<String> imports, List<String> macros, List<GlslParser.Symbol> symbols,
                         Map<String, List<GlslParser.Symbol>> members, List<GlslParser.Port> ports) {}
    public record StagePair(String vertex, String fragment) {}
    public record Vanilla(List<String> assets, Map<String, Shader> shaders,
                          Map<String, List<StagePair>> effects, List<String> macros) {}
    public record Overload(String signature, int min, int max, boolean fragment) {}
    public record Builtin(String en, String zh, String url, List<Overload> overloads) {
        public List<String> signatures(int version, ShaderWorkspace.Kind kind) {
            return overloads.stream().filter(o -> version >= o.min && version <= o.max)
                    .filter(o -> !o.fragment || kind != ShaderWorkspace.Kind.VERTEX)
                    .map(Overload::signature).toList();
        }
        public String summary(String locale) { return locale != null && locale.startsWith("zh") ? zh : en; }
    }

    private static final Gson GSON = new Gson();
    private static final Vanilla EMPTY = new Vanilla(List.of(), Map.of(), Map.of(), List.of());
    private static final Map<String, Vanilla> VANILLA = new ConcurrentHashMap<>();

    private ShaderCatalog() {}

    public static Vanilla vanilla(String version) {
        if (!ShaderWorkspace.VERSIONS.contains(version)) return EMPTY;
        return VANILLA.computeIfAbsent(version, name -> {
            try (var reader = read(name)) {
                return GSON.fromJson(reader, Vanilla.class);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        });
    }

    public static Map<String, Builtin> builtins() { return Functions.ALL; }

    private static final class Functions {
        static final Map<String, Builtin> ALL = load();
        private static Map<String, Builtin> load() {
            try (var reader = read("glsl")) {
                return Collections.unmodifiableMap(GSON.fromJson(reader, new TypeToken<Map<String, Builtin>>() {}.getType()));
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
    }

    private static Reader read(String name) throws IOException {
        var stream = ShaderCatalog.class.getResourceAsStream("/shaders/" + name + ".json");
        if (stream == null) throw new FileNotFoundException(name);
        return new InputStreamReader(stream, StandardCharsets.UTF_8);
    }
}
