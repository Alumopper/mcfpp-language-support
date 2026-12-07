package top.mcfpp.language.shader;

import java.nio.file.Path;
import java.util.*;
import static top.mcfpp.language.shader.EffectJson.*;
import static top.mcfpp.language.shader.GlslParser.Problem;
import static top.mcfpp.language.shader.ShaderAnalysis.*;
import static top.mcfpp.language.shader.ShaderWorkspace.*;

final class PostEffectAnalysis {
    record Pair(String vertex, String fragment, Node vertexNode, Node fragmentNode) {}
    private record Rule(Type type, boolean required) {}
    private static final Map<String, Rule> ROOT = Map.of("targets", optional(Type.OBJECT), "passes", required(Type.ARRAY));
    private static final Map<String, Rule> PASS = Map.of(
            "vertex_shader", required(Type.STRING), "fragment_shader", required(Type.STRING), "inputs", optional(Type.ARRAY),
            "output", required(Type.STRING), "uniforms", optional(Type.OBJECT));
    private static final Map<String, Rule> TARGET = Map.of("width", optional(Type.NUMBER), "height", optional(Type.NUMBER),
            "persistent", optional(Type.BOOLEAN), "clear_color", optional(null));
    private static final Map<String, Rule> TARGET_INPUT = Map.of("sampler_name", required(Type.STRING), "target", required(Type.STRING),
            "bilinear", optional(Type.BOOLEAN), "use_depth_buffer", optional(Type.BOOLEAN));
    private static final Map<String, Rule> TEXTURE_INPUT = Map.of("sampler_name", required(Type.STRING), "location", required(Type.STRING),
            "width", required(Type.NUMBER), "height", required(Type.NUMBER), "bilinear", optional(Type.BOOLEAN));
    private static final Map<String, Rule> UNIFORM = Map.of("name", optional(Type.STRING), "type", required(Type.STRING), "value", required(null));
    private static final List<String> UNIFORM_TYPES = List.of("int", "ivec3", "float", "vec2", "vec3", "vec4", "matrix4x4");
    private static final List<String> LEGACY_TARGETS = List.of("minecraft:translucent", "minecraft:item_entity",
            "minecraft:particles", "minecraft:weather", "minecraft:clouds");

    private final View view;
    private final Path file;
    private final String text;
    private final EffectJson json;
    private final Map<String, Node> targets = new LinkedHashMap<>();
    private final List<Problem> problems = new ArrayList<>();
    private final List<Information> links = new ArrayList<>();
    private final List<Pair> pairs = new ArrayList<>();
    private final List<Map.Entry<Node, Map<String, Rule>>> objects = new ArrayList<>();
    private final Map<Node, String> values = new LinkedHashMap<>();

    PostEffectAnalysis(View view, Path file, String text) {
        this.view = view;
        this.file = file;
        this.text = text;
        this.json = new EffectJson(text);
        register(json.root, ROOT);
        var targetMap = json.root.property("targets");
        if (targetMap != null) {
            for (Property target : targetMap.properties()) {
                String id = normalize(target.key().text());
                targets.put(id, target.key());
                register(target.value(), TARGET);
                validateColor(target.value().property("clear_color"));
            }
        }
        var passes = json.root.property("passes");
        if (passes != null) for (Node pass : passes.items()) analyzePass(pass);
        problems.addAll(json.problems);
    }

    List<Problem> problems() { return List.copyOf(problems); }
    List<Pair> pairs() { return List.copyOf(pairs); }

    private void analyzePass(Node pass) {
        register(pass, PASS);
        Node vertex = value(pass, "vertex_shader");
        Node fragment = value(pass, "fragment_shader");
        String vertexAsset = asset(vertex, Kind.VERTEX);
        String fragmentAsset = asset(fragment, Kind.FRAGMENT);
        if (vertexAsset != null && fragmentAsset != null) pairs.add(new Pair(vertexAsset, fragmentAsset, vertex, fragment));
        renderTarget(value(pass, "output"));
        Node inputs = pass.property("inputs");
        if (inputs != null) for (Node input : inputs.items()) {
            Map<String, Rule> rules = new LinkedHashMap<>(TARGET_INPUT);
            rules.putAll(TEXTURE_INPUT);
            boolean texture = input.property("location") != null;
            if (texture || input.property("target") != null) register(input, texture ? TEXTURE_INPUT : TARGET_INPUT);
            else {
                objects.add(Map.entry(input, rules));
                if (json.problems.isEmpty()) problem(input, "Expected a target or texture location");
            }
            asset(value(input, "location"), Kind.TEXTURE);
            renderTarget(value(input, "target"));
        }
        Node uniforms = pass.property("uniforms");
        if (uniforms != null) for (Property uniform : uniforms.properties()) {
            if (uniform.value().type() != Type.ARRAY) problem(uniform.value(), "Expected an array of uniform entries");
            for (Node entry : uniform.value().items()) {
                register(entry, UNIFORM);
                Node type = value(entry, "type");
                if (type != null && !view.version().isEmpty()) validateUniform(type, entry.property("value"));
            }
        }
    }

    private void validateColor(Node color) {
        if (color == null || view.version().isEmpty() || !json.problems.isEmpty()) return;
        if (!integer(color) && !components(color, 4, false)) problem(color, "Expected an ARGB integer or four color components");
    }

    private void validateUniform(Node type, Node value) {
        if (!UNIFORM_TYPES.contains(type.text())) {
            problem(type, "Unknown uniform type " + type.text());
            return;
        }
        if (value == null || !json.problems.isEmpty()) return;
        boolean valid = switch (type.text()) {
            case "int" -> integer(value);
            case "float" -> value.type() == Type.NUMBER;
            case "ivec3" -> components(value, 3, true);
            case "vec2" -> components(value, 2, false);
            case "vec3" -> components(value, 3, false);
            case "vec4" -> components(value, 4, false);
            default -> components(value, 16, false);
        };
        if (!valid) problem(value, "Invalid value for " + type.text() + " uniform");
    }

    private static boolean components(Node node, int count, boolean integers) {
        return node.type() == Type.ARRAY && node.items().size() == count
                && node.items().stream().allMatch(item -> integers ? integer(item) : item.type() == Type.NUMBER);
    }

    private static boolean integer(Node node) {
        if (node.type() != Type.NUMBER) return false;
        try { Integer.parseInt(node.text()); return true; }
        catch (NumberFormatException invalid) { return false; }
    }

    private void register(Node node, Map<String, Rule> rules) {
        if (node.type() != Type.OBJECT) { problem(node, "Expected a JSON object"); return; }
        objects.add(Map.entry(node, rules));
        if (view.version().isEmpty() || !json.problems.isEmpty()) return;
        rules.forEach((field, rule) -> {
            Node value = node.property(field);
            if (value == null) {
                if (rule.required) problems.add(new Problem(node.start(), Math.min(node.start() + 1, text.length()), "Missing '" + field + "'"));
            } else if (rule.type != null && value.type() != rule.type) {
                problem(value, "Expected " + rule.type.name().toLowerCase(Locale.ROOT) + " for '" + field + "'");
            }
        });
    }

    private Node value(Node field, String name) {
        Node value = field.property(name);
        if (value != null && (value.type() == Type.STRING || value.type() == Type.MISSING)) values.put(value, name);
        return value != null && value.type() == Type.STRING ? value : null;
    }

    private String asset(Node node, Kind kind) {
        if (node == null) return null;
        String id = normalize(node.text());
        if (!validId(id)) { problem(node, "Invalid Minecraft resource ID"); return null; }
        String directory = kind == Kind.TEXTURE ? "/textures/effect/" : "/shaders/";
        String suffix = switch (kind) { case VERTEX -> ".vsh"; case FRAGMENT -> ".fsh"; default -> ".png"; };
        String asset = id.replace(":", directory) + suffix;
        var target = view.targets().get(asset);
        if (target != null) link(node, resourceDocumentation(view, target), Destination.of(target, 0));
        else if (!view.version().isEmpty() || !id.startsWith("minecraft:")) problem(node, "Missing " + label(kind) + " " + id);
        return asset;
    }

    private void renderTarget(Node node) {
        if (node == null) return;
        String name = normalize(node.text());
        Node target = targets.get(name);
        if (target != null) link(node, "Render target **" + target.text() + "**", new Destination(file.toString(), null, target.start() + 1));
        else if (external().contains(name)) link(node, "Minecraft render target **" + name + "**", null);
        else if (!view.version().isEmpty()) problem(node, "Unknown render target " + name);
    }

    private List<String> external() {
        var result = new ArrayList<>(List.of("minecraft:main", "minecraft:entity_outline"));
        if (!view.modern()) result.addAll(LEGACY_TARGETS);
        return result;
    }

    Information information(int offset) {
        return links.stream().filter(link -> link.start() <= offset && offset <= link.end()).findFirst().orElse(null);
    }

    List<Proposal> completion(int offset) {
        var result = new LinkedHashMap<String, Proposal>();
        for (var entry : values.entrySet()) {
            Node node = entry.getKey();
            if (!node.contains(offset)) continue;
            int start = node.type() == Type.STRING ? node.start() + 1 : node.start();
            int end = node.type() == Type.STRING && node.end() > start && text.charAt(node.end() - 1) == '"' ? node.end() - 1 : node.end();
            if (offset < start || offset > end) continue;
            String name = entry.getValue();
            switch (name) {
                case "vertex_shader" -> resourceProposals(result, Kind.VERTEX, start, end, offset, node.type() == Type.STRING);
                case "fragment_shader" -> resourceProposals(result, Kind.FRAGMENT, start, end, offset, node.type() == Type.STRING);
                case "location" -> resourceProposals(result, Kind.TEXTURE, start, end, offset, node.type() == Type.STRING);
                case "target", "output" -> {
                    for (var target : targets.values()) proposal(result, target.text(), "Render target", "", start, end, node.type() == Type.STRING);
                    for (String target : external()) proposal(result, target, "Minecraft render target", "", start, end, node.type() == Type.STRING);
                }
                case "type" -> {
                    for (String type : UNIFORM_TYPES) proposal(result, type, "Uniform type", "", start, end, node.type() == Type.STRING);
                }
                default -> {}
            }
            return filtered(result.values(), text.substring(start, offset));
        }
        for (var object : objects.reversed()) {
            if (!object.getKey().contains(offset)) continue;
            int start = offset, end = offset;
            boolean quoted = false;
            for (var field : object.getKey().properties()) {
                if (field.value().contains(offset)) return List.of();
                if (!field.key().contains(offset)) continue;
                start = field.key().start() + 1;
                end = field.key().end();
                if (end > start && text.charAt(end - 1) == '"') end--;
                quoted = true;
                if (offset < start || offset > end) return List.of();
                break;
            }
            for (String property : object.getValue().keySet()) {
                if (object.getKey().property(property) != null && !quoted) continue;
                if (quoted) add(result, property, "Post effect property", "field", "", start, end);
                else result.put(property, new Proposal(property, "\"" + property + "\": ", "Post effect property", "field", "", start, end));
            }
            return filtered(result.values(), text.substring(start, offset));
        }
        return List.of();
    }

    private void resourceProposals(Map<String, Proposal> result, Kind kind, int start, int end, int offset, boolean quoted) {
        view.targets().forEach((asset, target) -> {
            if (kind(asset) != kind) return;
            int namespace = asset.indexOf('/');
            String prefix = kind == Kind.TEXTURE ? "/textures/effect/" : "/shaders/";
            if (!asset.startsWith(prefix, namespace)) return;
            String id = asset.substring(0, namespace) + ":" + asset.substring(namespace + prefix.length(), asset.lastIndexOf('.'));
            if (id.startsWith("minecraft:") && !text.substring(start, offset).contains(":") && !id.startsWith(text.substring(start, offset))) {
                id = id.substring("minecraft:".length());
            }
            proposal(result, id, label(kind), resourceDocumentation(view, target), start, end, quoted);
        });
    }

    private static void proposal(Map<String, Proposal> result, String label, String detail, String doc, int start, int end, boolean quoted) {
        String insert = quoted ? label : "\"" + label + "\"";
        result.put(label, new Proposal(label, insert, detail, "reference", doc, start, end));
    }

    private static String label(Kind kind) {
        return switch (kind) { case VERTEX -> "vertex shader"; case FRAGMENT -> "fragment shader"; default -> "effect texture"; };
    }

    private static Rule optional(Type type) { return new Rule(type, false); }
    private static Rule required(Type type) { return new Rule(type, true); }
    private static String normalize(String id) { return id.contains(":") ? id : "minecraft:" + id; }

    private void link(Node node, String documentation, Destination destination) {
        links.add(new Information(node.start() + 1, Math.max(node.start() + 1, node.end() - 1), documentation, destination));
    }

    private void problem(Node node, String message) {
        problems.add(new Problem(node.start(), node.end(), message));
    }
}
