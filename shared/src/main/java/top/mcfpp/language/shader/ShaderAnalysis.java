package top.mcfpp.language.shader;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;
import static top.mcfpp.language.shader.GlslParser.*;
import static top.mcfpp.language.shader.ShaderWorkspace.*;

public final class ShaderAnalysis {
    public record Proposal(String label, String insert, String detail, String category, String documentation, int start, int end) {}
    public record Destination(String path, String entry, int offset) {
        static Destination of(Target target, int offset) {
            return target == null || target.path() == null ? null : new Destination(target.path().toString(), target.entry(), offset);
        }
    }
    public record Information(int start, int end, String markdown, Destination destination) {}
    private record Imported(Symbol symbol, Target target) {}
    private record BranchAnalysis(int marker, ShaderAnalysis analysis) {}

    private static final Pattern IMPORT_CURSOR = Pattern.compile("(?s)^#\\s*(?:moj_import|include)\\s*([<\"])([^>\"\\r\\n]*)[>\"]?.*");
    private static final Pattern DIRECTIVE_CURSOR = Pattern.compile("#\\s*[a-z_]*");
    private static final Pattern CONDITIONAL_CURSOR = Pattern.compile("#\\s*(if|elif|ifdef|ifndef)\\b.*");
    private static final Pattern VECTOR = Pattern.compile("[biud]?vec([234])");
    private static final Set<String> VERTEX_VARIABLES = Set.of("gl_Position", "gl_PointSize", "gl_VertexID", "gl_InstanceID", "gl_VertexIndex", "gl_InstanceIndex");
    private static final Set<String> FRAGMENT_VARIABLES = Set.of("gl_FragCoord", "gl_FrontFacing", "gl_PointCoord", "gl_FragDepth",
            "gl_SampleID", "gl_SamplePosition", "gl_SampleMask", "gl_SampleMaskIn", "gl_PrimitiveID");
    private static final Set<String> RENDERPEARL_MACROS = Set.of("RENDERPEARL_DEPTH_IS_ZERO_TO_ONE",
            "RENDERPEARL_EXPLICIT_DEPTH_INVARIANCE", "RENDERPEARL_INSTANCE_INDEX_INCLUDES_BASE_INSTANCE");
    private static final List<String> TYPES = List.of("void", "bool", "int", "uint", "float", "double", "vec2", "vec3", "vec4",
            "ivec2", "ivec3", "ivec4", "uvec2", "uvec3", "uvec4", "bvec2", "bvec3", "bvec4", "dvec2", "dvec3", "dvec4",
            "mat2", "mat3", "mat4", "mat2x3", "mat2x4", "mat3x2", "mat3x4", "mat4x2", "mat4x3",
            "sampler1D", "sampler2D", "sampler3D", "samplerCube", "sampler2DArray", "sampler2DShadow", "sampler2DMS",
            "isampler2D", "usampler2D", "samplerBuffer", "image2D", "atomic_uint");

    private final View view;
    private final Path file;
    private final String text;
    private final List<GlslLexer.Token> tokens;
    private final List<GlslBranches.Branch> branches;
    private final Map<String, String> macros = new LinkedHashMap<>();
    private final Set<String> visiting = new HashSet<>();
    private final Set<String> included = new HashSet<>();
    private final Set<String> indexedMacros = new HashSet<>();
    private boolean incompleteImports;
    private final List<Imported> imports = new ArrayList<>();
    private final List<Information> links = new ArrayList<>();
    private final List<Problem> problems = new ArrayList<>();
    private final Map<String, List<Symbol>> members = new LinkedHashMap<>();
    private final GlslPreprocessor.Result preprocessed;
    private final Result parsed;
    private volatile BranchAnalysis recentBranch;

    public ShaderAnalysis(View view, Path file, String text) {
        this(view, file, text, GlslLexer.lex(text), null, Map.of(), Map.of());
    }

    private ShaderAnalysis(View view, Path file, String text, List<GlslLexer.Token> tokens,
                           List<GlslBranches.Branch> branches, Map<String, Boolean> flags,
                           Map<Integer, Integer> selections) {
        this.view = view;
        this.file = file;
        this.text = text;
        this.tokens = tokens;
        this.branches = branches == null ? GlslBranches.read(tokens, text.length()) : branches;
        int defaultVersion = view.modern() ? 330 : 150;
        macros.putAll(defaultMacros(defaultVersion));
        flags.forEach((name, enabled) -> {
            if (enabled) macros.put(name, "1");
            else macros.remove(name);
        });
        visiting.add(view.asset());
        preprocessed = GlslPreprocessor.process(tokens, view, macros, defaultVersion, selections,
                item -> include(item, view.asset(), true));
        visiting.clear();
        problems.addAll(preprocessed.problems());
        parsed = GlslParser.parse(preprocessed.tokens(), imports.stream().map(Imported::symbol).toList(), text.length());
        members.putAll(parsed.members());
        problems.addAll(parsed.problems());
    }

    public List<Problem> diagnostics() {
        var result = new ArrayList<>(problems);
        result.addAll(undefinedVariables());
        if (view.kind() != Kind.INCLUDE && !text.isBlank() && problems.isEmpty() &&
                parsed.exports().stream().noneMatch(s -> s.name().equals("main") && s.category().equals("function"))) {
            result.add(new Problem(0, Math.min(1, text.length()), "Expected a main() entry point"));
        }
        if (view.modern() && view.kind() != Kind.INCLUDE) for (Port port : parsed.ports()) {
            if (!port.name().startsWith("gl_") && port.location() == null)
                result.add(new Problem(port.start(), port.end(), "Minecraft 26.3 requires a location for shader inputs and outputs"));
        }
        var active = new HashSet<>(preprocessed.activeBranches());
        var attempted = new HashSet<Map<String, Boolean>>();
        var defines = gameDefines();
        var defaults = defaultMacros(preprocessed.version());
        for (var branch : branches) {
            if (active.contains(branch.marker())) continue;
            var flags = GlslBranches.variant(branch, defines, defaults);
            if (flags == null || flags.isEmpty() || !attempted.add(flags)) continue;
            var variant = new ShaderAnalysis(view, file, text, tokens, branches, flags, Map.of());
            if (active.addAll(variant.preprocessed.activeBranches())) {
                result.addAll(variant.problems);
                result.addAll(variant.undefinedVariables());
            }
        }
        return result.stream().distinct().toList();
    }

    private List<Problem> undefinedVariables() {
        // Include files can reference globals declared by whichever stage imports them.
        if (view.kind() == Kind.INCLUDE || incompleteImports || !problems.isEmpty()) return List.of();
        var known = gameDefines();
        known.addAll(indexedMacros);
        known.addAll(Set.of("__LINE__", "__FILE__", "GL_core_profile", "GL_compatibility_profile", "GL_ES"));
        for (var imported : imports) {
            if (imported.symbol.category().equals("variable")) known.add(imported.symbol.name());
        }
        return parsed.unresolvedVariables().stream()
                .filter(token -> !known.contains(token.text()) && !token.text().startsWith("gl_"))
                .filter(token -> !preprocessed.macroUses().contains(token.start()))
                .map(token -> new Problem(token.start(), token.end(), "Undefined GLSL variable '" + token.text() + "'", true))
                .distinct().toList();
    }

    List<GlslLexer.Token> tokens() { return tokens; }

    private Map<String, String> defaultMacros(int version) {
        var defaults = new HashMap<String, String>();
        defaults.put("__VERSION__", Integer.toString(version));
        if (view.modern()) defaults.put("RENDERPEARL_EXPLICIT_DEPTH_INVARIANCE", "1");
        // These two pipelines supply values used unconditionally by their stages.
        if (!view.version().isEmpty() && view.asset().equals("minecraft/shaders/core/rendertype_end_portal.fsh")) {
            defaults.put("PORTAL_LAYERS", "15");
        }
        if (view.modern() && view.asset().equals("minecraft/shaders/core/oit_composite.fsh")) {
            defaults.put("OIT", "1");
        }
        return defaults;
    }

    private Set<String> gameDefines() {
        var defines = new HashSet<>(view.vanilla().macros());
        if (view.modern()) defines.addAll(RENDERPEARL_MACROS);
        return defines;
    }

    private ShaderAnalysis at(int offset) {
        for (var branch : branches.reversed()) {
            if (!branch.contains(offset)) continue;
            if (preprocessed.activeBranches().contains(branch.marker())) return this;
            var recent = recentBranch;
            if (recent != null && recent.marker == branch.marker()) return recent.analysis;
            var flags = GlslBranches.variant(branch, gameDefines(), defaultMacros(preprocessed.version()));
            ShaderAnalysis selected = null;
            if (flags != null && !flags.isEmpty()) {
                var variant = new ShaderAnalysis(view, file, text, tokens, branches, flags, Map.of());
                if (variant.preprocessed.activeBranches().contains(branch.marker())) selected = variant;
            }
            if (selected == null) selected = new ShaderAnalysis(view, file, text, tokens, branches, Map.of(), branch.selections());
            recentBranch = new BranchAnalysis(branch.marker(), selected);
            return selected;
        }
        return this;
    }

    static List<Problem> comparePorts(List<Port> vertex, List<Port> fragment, boolean modern, boolean reportVertex) {
        var problems = new ArrayList<Problem>();
        for (Port input : fragment) {
            if (!input.direction().equals("in") || input.name().startsWith("gl_") || modern && input.location() == null) continue;
            Port output = vertex.stream().filter(p -> p.direction().equals("out"))
                    .filter(p -> modern ? input.location().equals(p.location()) : input.name().equals(p.name())).findFirst().orElse(null);
            if (output == null) {
                if (!reportVertex) problems.add(new Problem(input.start(), input.end(), "No matching vertex output for " + input.name()));
            } else if (!output.type().equals(input.type())) {
                Port own = reportVertex ? output : input;
                problems.add(new Problem(own.start(), own.end(), "Shader interface type mismatch: " + output.type() + " → " + input.type()));
            }
        }
        return problems;
    }

    List<Port> ports() { return problems.isEmpty() ? parsed.ports() : List.of(); }

    private void include(GlslPreprocessor.Import item, String source, boolean direct) {
        String asset = includeAsset(view, source, item.path(), item.quoted());
        var target = asset == null ? null : view.targets().get(asset);
        if (asset == null || target == null) {
            incompleteImports = true;
            if (direct && (asset == null || !view.version().isEmpty() || !asset.startsWith("minecraft/"))) {
                problems.add(new Problem(item.start(), item.end(), asset == null ? "Invalid shader import path" : "Missing shader import " + item.path()));
            }
            return;
        }
        if (direct) links.add(new Information(item.start(), item.end(), resourceDocumentation(view, target), Destination.of(target, 0)));
        if (visiting.contains(asset) || !included.add(asset) || visiting.size() >= 64) return;
        visiting.add(asset);
        try {
            if (target.path() == null) {
                var builtin = view.vanilla().shaders().get(asset);
                if (builtin != null) {
                    for (String nested : builtin.imports()) include(new GlslPreprocessor.Import(nested, false, 0, 0), asset, false);
                    builtin.symbols().forEach(symbol -> imports.add(new Imported(symbol, target)));
                    members.putAll(builtin.members());
                    indexedMacros.addAll(builtin.macros());
                } else incompleteImports = true;
            } else {
                String sourceText = target.read(view.unsaved());
                int version = Integer.parseInt(macros.get("__VERSION__"));
                var processed = GlslPreprocessor.process(GlslLexer.lex(sourceText), view, macros, version, Map.of(),
                        nested -> include(nested, asset, false));
                var result = GlslParser.parse(processed.tokens(), imports.stream().map(Imported::symbol).toList(), sourceText.length());
                incompleteImports |= !processed.problems().isEmpty() || !result.problems().isEmpty();
                result.exports().forEach(symbol -> imports.add(new Imported(symbol, target)));
                members.putAll(result.members());
            }
        } catch (IOException | NumberFormatException failure) {
            incompleteImports = true;
            if (direct) problems.add(new Problem(item.start(), item.end(), "Unable to read shader import " + item.path()));
        } finally {
            visiting.remove(asset);
        }
    }

    static String includeAsset(View view, String source, String path, boolean quoted) {
        if (quoted && !view.modern()) {
            if (path.indexOf(':') >= 0 || path.startsWith("/") || path.contains("\\")) return null;
            try {
                Path resolved = Path.of(source).getParent().resolve(path).normalize();
                String asset = resolved.toString().replace('\\', '/');
                if (!asset.startsWith(source.substring(0, source.indexOf('/')) + "/shaders/")) return null;
                return kind(asset) == Kind.INCLUDE ? asset : null;
            } catch (IllegalArgumentException invalid) {
                return null;
            }
        }
        String id = path.contains(":") ? path : "minecraft:" + path;
        if (!validId(id)) return null;
        String asset = id.replace(":", "/shaders/include/");
        return kind(asset) == Kind.INCLUDE ? asset : null;
    }

    static String resourceDocumentation(View view, Target target) {
        String title = "**" + target.asset() + "**";
        if (target.path() == null || target.entry() != null && target.path().getFileName().toString().endsWith(".jar")) {
            title += "\n\nMinecraft " + view.version();
            var shader = view.vanilla().shaders().get(target.asset());
            if (shader != null && !shader.symbols().isEmpty()) title += "\n\n" + signatures(shader.symbols().stream().map(Symbol::signature).distinct().toList());
        }
        return title;
    }

    public List<Proposal> completion(int offset, String locale) {
        return at(offset).completionAt(offset, locale);
    }

    private List<Proposal> completionAt(int offset, String locale) {
        var directive = tokens.stream().filter(t -> t.kind() == GlslLexer.Kind.DIRECTIVE && t.start() <= offset && t.end() >= offset).findFirst().orElse(null);
        if (directive != null) return directiveCompletion(directive, offset);
        if (tokens.stream().anyMatch(t -> t.start() <= offset && t.end() > offset && t.kind() == GlslLexer.Kind.COMMENT)) return List.of();
        int start = wordStart(text, offset), end = wordEnd(text, offset);
        String prefix = text.substring(start, offset);
        var result = new LinkedHashMap<String, Proposal>();
        if (start > 0 && text.charAt(start - 1) == '.') {
            for (Symbol member : memberCompletion(start - 1, offset)) add(result, member.name(), member.signature(), member.category(), "", start, end);
        } else {
            for (Symbol symbol : visible(offset)) add(result, symbol.name(), symbol.signature(), symbol.category(), "", start, end);
            for (String type : TYPES) {
                if (preprocessed.version() < 400 && (type.equals("double") || type.startsWith("dvec"))
                        && !preprocessed.extensions().contains("GL_ARB_gpu_shader_fp64")) continue;
                add(result, type, "GLSL", "type", "", start, end);
            }
            for (String name : KEYWORDS) add(result, name, "GLSL", "keyword", "", start, end);
            for (String name : QUALIFIERS) add(result, name, "GLSL", "keyword", "", start, end);
            if (view.kind() != Kind.FRAGMENT) for (String name : VERTEX_VARIABLES) {
                if (!view.modern() && name.endsWith("Index")) continue;
                add(result, name, "GLSL", "variable", "", start, end);
            }
            if (view.kind() != Kind.VERTEX) for (String name : FRAGMENT_VARIABLES) add(result, name, "GLSL", "variable", "", start, end);
            addMacros(result, start, end);
            ShaderCatalog.builtins().forEach((name, doc) -> {
                if (!name.regionMatches(true, 0, prefix, 0, prefix.length()) || result.containsKey(name)) return;
                var signatures = builtinSignatures(name, doc);
                if (!signatures.isEmpty()) add(result, name, signatures.getFirst(), "function", builtinDoc(doc, signatures, locale), start, end);
            });
        }
        return filtered(result.values(), prefix);
    }

    private List<Symbol> memberCompletion(int dot, int offset) {
        int end = dot;
        while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) end--;
        boolean indexed = end > 0 && text.charAt(end - 1) == ']';
        if (indexed) {
            int depth = 1;
            for (end -= 2; end >= 0; end--) {
                if (text.charAt(end) == ']') depth++;
                if (text.charAt(end) == '[' && --depth == 0) break;
            }
            end = Math.max(0, end);
        }
        String receiver = text.substring(wordStart(text, end), end);
        String type = visible(offset).stream().filter(s -> s.name().equals(receiver)).map(Symbol::type).findFirst().orElse("");
        if (indexed && type.contains("[")) type = type.substring(0, type.indexOf('[')) + type.substring(type.indexOf(']') + 1);
        if (type.contains("[")) return List.of(new Symbol("length", "int", "int length()", "function", 0));
        var vector = VECTOR.matcher(type);
        if (vector.matches()) {
            var swizzles = new ArrayList<Symbol>();
            int width = Integer.parseInt(vector.group(1));
            for (String alphabet : List.of("xyzw", "rgba", "stpq")) {
                swizzles(alphabet.substring(0, width), "", type.substring(0, type.length() - 1), swizzles);
            }
            return swizzles;
        }
        return members.getOrDefault(type, List.of());
    }

    private static void swizzles(String alphabet, String prefix, String vector, List<Symbol> symbols) {
        if (prefix.length() == 4) return;
        for (int i = 0; i < alphabet.length(); i++) {
            String name = prefix + alphabet.charAt(i);
            String type = name.length() == 1 ? switch (vector) {
                case "ivec" -> "int"; case "uvec" -> "uint"; case "bvec" -> "bool"; case "dvec" -> "double"; default -> "float";
            } : vector + name.length();
            symbols.add(new Symbol(name, type, type, "field", 0));
            swizzles(alphabet, name, vector, symbols);
        }
    }

    private List<Proposal> directiveCompletion(GlslLexer.Token directive, int offset) {
        var result = new LinkedHashMap<String, Proposal>();
        var importMatch = IMPORT_CURSOR.matcher(directive.text());
        if (importMatch.matches() && offset >= directive.start() + importMatch.start(2)) {
            int start = directive.start() + importMatch.start(2), end = directive.start() + importMatch.end(2);
            if (offset > end) return List.of();
            boolean relative = importMatch.group(1).equals("\"") && !view.modern();
            String prefix = text.substring(start, offset);
            view.targets().forEach((asset, target) -> {
                if (kind(asset) != Kind.INCLUDE) return;
                String id = includeId(view.asset(), asset, relative);
                if (id == null) return;
                if (!relative && id.startsWith("minecraft:") && !prefix.contains(":") && !id.startsWith(prefix)) id = id.substring("minecraft:".length());
                add(result, id, asset, "reference", resourceDocumentation(view, target), start, end);
            });
            return filtered(result.values(), prefix);
        }
        String before = text.substring(directive.start(), offset);
        int start = wordStart(text, offset), end = wordEnd(text, offset);
        if (DIRECTIVE_CURSOR.matcher(before).matches()) {
            for (String name : GlslPreprocessor.directives()) {
                if (!view.version().isEmpty() && (name.equals("include") || name.equals("moj_import")) && !name.equals(view.directive())) continue;
                add(result, name, "GLSL preprocessor", "keyword", "", start, end);
            }
        } else if (CONDITIONAL_CURSOR.matcher(before).matches()) {
            addMacros(result, start, end);
        }
        return filtered(result.values(), text.substring(start, offset));
    }

    private void addMacros(Map<String, Proposal> result, int start, int end) {
        for (String name : macros.keySet()) add(result, name, "Preprocessor macro", "variable", "", start, end);
        for (String name : view.vanilla().macros()) add(result, name, "Minecraft macro", "variable", "", start, end);
        if (view.modern()) for (String name : RENDERPEARL_MACROS) add(result, name, "Minecraft macro", "variable", "", start, end);
    }

    private static String includeId(String source, String asset, boolean relative) {
        String namespace = asset.substring(0, asset.indexOf('/'));
        if (relative) {
            if (!source.startsWith(namespace + "/")) return null;
            return Path.of(source).getParent().relativize(Path.of(asset)).toString().replace('\\', '/');
        }
        String prefix = namespace + "/shaders/include/";
        return asset.startsWith(prefix) ? namespace + ":" + asset.substring(prefix.length()) : null;
    }

    public Information information(int offset, String locale) {
        return at(offset).informationAt(offset, locale);
    }

    private Information informationAt(int offset, String locale) {
        for (Information link : links) if (link.start <= offset && offset <= link.end) return link;
        int start = wordStart(text, offset), end = wordEnd(text, offset);
        if (start == end) return null;
        String name = text.substring(start, end);
        var relevant = parsed.visible(offset).stream().filter(s -> s.name().equals(name)).toList();
        if (!relevant.isEmpty()) {
            var symbol = relevant.getLast();
            return new Information(start, end, signatures(relevant.stream().map(Symbol::signature).toList()),
                    new Destination(file.toString(), null, symbol.offset()));
        }
        var imported = imports.stream().filter(symbol -> symbol.symbol.name().equals(name)).toList();
        if (!imported.isEmpty()) {
            var last = imported.getLast();
            return new Information(start, end, signatures(imported.stream().map(s -> s.symbol.signature()).distinct().toList()) +
                    "\n\n" + last.target.asset(), Destination.of(last.target, last.symbol.offset()));
        }
        var builtin = ShaderCatalog.builtins().get(name);
        if (builtin == null) return null;
        var signatures = builtinSignatures(name, builtin);
        return signatures.isEmpty() ? null : new Information(start, end, builtinDoc(builtin, signatures, locale), null);
    }

    private List<Symbol> visible(int offset) {
        var result = new ArrayList<>(imports.stream().map(Imported::symbol).toList());
        result.addAll(parsed.visible(offset));
        return result.reversed();
    }

    private List<String> builtinSignatures(String name, ShaderCatalog.Builtin builtin) {
        var signatures = new LinkedHashSet<>(builtin.signatures(preprocessed.version(), view.kind()));
        if (preprocessed.extensions().contains("GL_ARB_gpu_shader_fp64")) {
            builtin.signatures(400, view.kind()).stream().filter(s -> s.contains("genDType") || s.contains("double") || s.contains("dvec"))
                    .forEach(signatures::add);
        }
        if (preprocessed.extensions().contains("GL_ARB_derivative_control") &&
                (name.startsWith("dFdx") || name.startsWith("dFdy") || name.startsWith("fwidth"))) {
            signatures.addAll(builtin.signatures(450, view.kind()));
        }
        return List.copyOf(signatures);
    }

    private static String builtinDoc(ShaderCatalog.Builtin doc, List<String> signatures, String locale) {
        return signatures(signatures) + "\n\n" + doc.summary(locale) + "\n\n[Khronos](" + doc.url() + ")";
    }

    private static String signatures(List<String> entries) {
        String fence = Character.toString(96).repeat(3);
        return fence + "glsl\n" + String.join("\n", entries).replace(fence, "") + "\n" + fence;
    }

    static void add(Map<String, Proposal> proposals, String label, String detail, String category, String documentation, int start, int end) {
        proposals.putIfAbsent(label, new Proposal(label, label, detail, category, documentation, start, end));
    }

    static List<Proposal> filtered(Collection<Proposal> proposals, String prefix) {
        return proposals.stream().filter(item -> item.label().regionMatches(true, 0, prefix, 0, prefix.length()))
                .sorted(Comparator.comparing(Proposal::label)).toList();
    }

    static int wordStart(String text, int at) {
        while (at > 0 && word(text.charAt(at - 1))) at--;
        return at;
    }

    static int wordEnd(String text, int at) {
        while (at < text.length() && word(text.charAt(at))) at++;
        return at;
    }

    private static boolean word(char c) { return Character.isLetterOrDigit(c) || c == '_'; }
}
