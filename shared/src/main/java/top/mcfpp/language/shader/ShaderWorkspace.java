package top.mcfpp.language.shader;

import com.google.gson.*;
import top.mcfpp.api.resources.PackFormat;
import top.mcfpp.api.resources.VanillaPacks;
import top.mcfpp.language.ProjectConfiguration;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipFile;

/** Resolves effective pack resources with the same overlay rules as the compiler. */
public final class ShaderWorkspace {
    public static final List<String> VERSIONS = List.of("26.3", "26.2", "26.1", "1.21.8");

    public enum Kind { VERTEX, FRAGMENT, INCLUDE, EFFECT, TEXTURE }

    public record Target(Path path, String entry, String asset) {
        public String read(Map<Path, String> unsaved) throws IOException {
            if (path == null) return "";
            if (entry == null) {
                String text = unsaved.get(path);
                return text == null ? Files.readString(path) : text;
            }
            try (var zip = new ZipFile(path.toFile())) {
                var item = zip.getEntry(entry);
                if (item == null) throw new NoSuchFileException(entry);
                try (var input = zip.getInputStream(item)) {
                    return new String(input.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
    }

    private record Context(Path root, Path assets, String version,
                           List<VanillaPacks.Dependency> dependencies, boolean standalone) {}
    private record CacheKey(Context context, Path client) {}
    private record Sources(Map<String, Target> targets, Map<Path, String> locations) {}

    public record View(String version, String asset, Kind kind, Map<String, Target> targets,
                       Map<Path, String> unsaved, ShaderCatalog.Vanilla vanilla) {
        public boolean modern() { return "26.3".equals(version); }
        public String directive() { return modern() ? "include" : "moj_import"; }
    }

    private volatile Map<CacheKey, Sources> cache = new ConcurrentHashMap<>();

    public void invalidate() { cache = new ConcurrentHashMap<>(); }

    /** Lightweight probe for file type detection, before an editor asks for an index. */
    public static boolean recognizesSource(Path file, List<Path> roots) {
        if (!candidate(file)) return false;
        var project = project(file, roots, Map.of());
        if (project != null && file.startsWith(project.targetPath())) return false;
        if (project != null && file.startsWith(project.assetsPath())) {
            return kind(relative(project.assetsPath(), file)) != null;
        }
        var scope = standalone(file, project, Map.of());
        if (scope == null) return false;
        if (file.startsWith(scope.assets)) return kind(relative(scope.assets, file)) != null;
        return kind(relative(scope.root.resolve(file.subpath(scope.root.getNameCount(), scope.root.getNameCount() + 2)), file)) != null;
    }

    public View view(Path file, Map<Path, String> unsaved, List<Path> workspaceRoots, Path configuredClient) {
        file = file.toAbsolutePath().normalize();
        if (!candidate(file)) return null;
        var project = project(file, workspaceRoots, unsaved);
        if (project != null && file.startsWith(project.targetPath())) return null;
        Context context;
        if (project != null && file.startsWith(project.assetsPath())) {
            context = new Context(project.root(), project.assetsPath(), project.version(), project.packs(), false);
        } else {
            context = standalone(file, project, unsaved);
        }
        if (context == null) return null;
        String version = VERSIONS.contains(context.version) ? context.version : "";
        Path client = clientJar(version, configuredClient);
        var sources = cache.computeIfAbsent(new CacheKey(context, client), ShaderWorkspace::scan);
        String asset = sources.locations.get(file);
        if (asset == null && file.startsWith(context.assets)) asset = relative(context.assets, file);
        Kind kind = kind(asset);
        if (kind == null || kind == Kind.TEXTURE) return null;
        return new View(version, asset, kind, sources.targets, unsaved, ShaderCatalog.vanilla(version));
    }

    public static boolean candidate(Path file) {
        String name = file.getFileName() == null ? "" : file.getFileName().toString();
        if (name.endsWith(".vsh") || name.endsWith(".fsh") || name.endsWith(".glsl")) return true;
        if (!name.endsWith(".json")) return false;
        for (Path part : file) if ("post_effect".equals(part.toString())) return true;
        return false;
    }

    public static Kind kind(String asset) {
        if (asset == null) return null;
        String[] parts = asset.split("/", 3);
        if (parts.length != 3 || !validId(parts[0] + ":" + parts[2])) return null;
        if ("post_effect".equals(parts[1]) && asset.endsWith(".json")) return Kind.EFFECT;
        if ("textures".equals(parts[1]) && asset.endsWith(".png")) return Kind.TEXTURE;
        if (!"shaders".equals(parts[1])) return null;
        if (asset.endsWith(".vsh")) return Kind.VERTEX;
        if (asset.endsWith(".fsh")) return Kind.FRAGMENT;
        if (asset.endsWith(".glsl")) return Kind.INCLUDE;
        return null;
    }

    public static boolean validId(String id) {
        int colon = id.indexOf(':');
        if (colon <= 0 || colon == id.length() - 1) return false;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || "_-.".indexOf(c) >= 0) continue;
            if (i == colon || i > colon && c == '/') continue;
            return false;
        }
        for (String part : id.substring(colon + 1).split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) return false;
        }
        return true;
    }

    private static ProjectConfiguration project(Path file, List<Path> roots, Map<Path, String> unsaved) {
        Path nearest = ProjectConfiguration.find(file);
        if (nearest != null) return configuration(nearest, unsaved);
        for (Path root : roots) {
            Path config = ProjectConfiguration.find(root);
            if (config == null) continue;
            var project = configuration(config, unsaved);
            if (project != null && (file.startsWith(project.assetsPath()) || file.startsWith(project.targetPath()))) return project;
        }
        return null;
    }

    private static ProjectConfiguration configuration(Path path, Map<Path, String> unsaved) {
        try {
            return unsaved.containsKey(path) ? ProjectConfiguration.parse(path, unsaved.get(path)) : ProjectConfiguration.read(path);
        } catch (IOException | IllegalArgumentException invalid) {
            return null;
        }
    }

    private static Context standalone(Path file, ProjectConfiguration project, Map<Path, String> unsaved) {
        for (Path root = file.getParent(); root != null; root = root.getParent()) {
            Path metadata = root.resolve("pack.mcmeta");
            if (!Files.isRegularFile(metadata) && !unsaved.containsKey(metadata)) continue;
            Path assets = root.resolve("assets");
            boolean declared = project != null && project.packs().stream().anyMatch(pack -> pack.kind().assets() && file.startsWith(pack.path()));
            String version = declared ? project.version() : inferVersion(metadata, unsaved);
            if (file.startsWith(assets)) return new Context(root, assets, version, List.of(), true);
            if (!version.isEmpty() && root.relativize(file).getNameCount() >= 5
                    && root.relativize(file).getName(1).toString().equals("assets")) {
                return new Context(root, assets, version, List.of(), true);
            }
            return null;
        }
        return null;
    }

    static String inferVersion(Path metadata, Map<Path, String> unsaved) {
        try {
            String text = unsaved.containsKey(metadata) ? unsaved.get(metadata) : Files.readString(metadata);
            var pack = JsonParser.parseString(text).getAsJsonObject().getAsJsonObject("pack");
            for (String version : VERSIONS) {
                var format = PackFormat.forVersion(version, true);
                PackFormat min;
                PackFormat max;
                if (PackFormat.modern(version)) {
                    min = endpoint(pack.get("min_format"), 0);
                    max = endpoint(pack.get("max_format"), Integer.MAX_VALUE);
                } else {
                    var range = pack.get("supported_formats");
                    if (range == null) range = pack.get("pack_format");
                    if (range == null) continue;
                    if (range.isJsonArray()) {
                        min = endpoint(range.getAsJsonArray().get(0), 0);
                        max = endpoint(range.getAsJsonArray().get(1), 0);
                    } else if (range.isJsonObject()) {
                        min = endpoint(range.getAsJsonObject().get("min_inclusive"), 0);
                        max = endpoint(range.getAsJsonObject().get("max_inclusive"), 0);
                    } else {
                        min = max = endpoint(range, 0);
                    }
                }
                if (min != null && max != null && min.compareTo(format) <= 0 && max.compareTo(format) >= 0) return version;
            }
        } catch (IOException | RuntimeException invalid) {
            return "";
        }
        return "";
    }

    private static PackFormat endpoint(JsonElement value, int minor) {
        if (value == null || value.isJsonNull()) return null;
        if (!value.isJsonArray()) return new PackFormat(value.getAsInt(), minor);
        var pair = value.getAsJsonArray();
        return new PackFormat(pair.get(0).getAsInt(), pair.size() > 1 ? pair.get(1).getAsInt() : minor);
    }

    private static Sources scan(CacheKey key) {
        var context = key.context;
        var targets = new LinkedHashMap<String, Target>();
        var locations = new HashMap<Path, String>();
        ShaderCatalog.vanilla(context.version).assets().forEach(asset ->
                targets.put(asset, new Target(key.client, key.client == null ? null : "assets/" + asset, asset)));
        for (var dependency : context.dependencies) {
            if (!dependency.kind().assets()) continue;
            try {
                addPack(VanillaPacks.open(dependency, context.version), targets, locations);
            } catch (IllegalArgumentException ignored) {
                // Existing project validation owns dependency metadata errors.
            }
        }
        directory(context.assets, targets, locations);
        if (context.standalone && VERSIONS.contains(context.version)) {
            try {
                addPack(VanillaPacks.open(context.root, VanillaPacks.Kind.RESOURCEPACK, context.version), targets, locations);
            } catch (IOException | IllegalArgumentException ignored) {
                // Keep base resources available while pack metadata is being edited.
            }
        }
        return new Sources(Collections.unmodifiableMap(targets), Map.copyOf(locations));
    }

    private static void addPack(VanillaPacks.Pack pack, Map<String, Target> targets, Map<Path, String> locations) {
        pack.entries().forEach((asset, entry) -> {
            if (kind(asset) == null) return;
            Path path = pack.archive() ? pack.path() : pack.path().resolve(entry);
            targets.put(asset, new Target(path, pack.archive() ? entry : null, asset));
            if (!pack.archive()) locations.put(path, asset);
        });
    }

    private static void directory(Path root, Map<String, Target> targets, Map<Path, String> locations) {
        if (!Files.isDirectory(root)) return;
        try (var paths = Files.walk(root)) {
            paths.filter(Files::isRegularFile).forEach(file -> {
                String asset = relative(root, file);
                if (kind(asset) == null) return;
                targets.put(asset, new Target(file, null, asset));
                locations.put(file, asset);
            });
        } catch (IOException | java.io.UncheckedIOException ignored) {
            // Files can disappear during a VFS refresh.
        }
    }

    static String relative(Path root, Path file) { return root.relativize(file).toString().replace('\\', '/'); }

    private static Path clientJar(String version, Path configured) {
        if (version.isEmpty()) return null;
        var candidates = new ArrayList<Path>();
        if (configured != null) {
            if (Files.isRegularFile(configured)) candidates.add(configured);
            else candidates.add(configured.resolve("versions").resolve(version).resolve(version + ".jar"));
        }
        Path home = Path.of(System.getProperty("user.home"));
        candidates.add(home.resolve(".minecraft/versions").resolve(version).resolve(version + ".jar"));
        candidates.add(home.resolve("Library/Application Support/minecraft/versions").resolve(version).resolve(version + ".jar"));
        String appData = System.getenv("APPDATA");
        if (appData != null) candidates.add(Path.of(appData, ".minecraft", "versions", version, version + ".jar"));
        for (Path path : candidates) {
            if (!Files.isRegularFile(path)) continue;
            try (var zip = new ZipFile(path.toFile())) {
                var info = zip.getEntry("version.json");
                if (info == null) continue;
                try (var input = zip.getInputStream(info)) {
                    var data = JsonParser.parseString(new String(input.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
                    if (version.equals(data.get("id").getAsString())) return path;
                }
            } catch (IOException | RuntimeException ignored) {
                // An incomplete or different version cannot supply the vanilla sources.
            }
        }
        return null;
    }
}
