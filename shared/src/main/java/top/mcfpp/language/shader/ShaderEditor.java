package top.mcfpp.language.shader;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import static top.mcfpp.language.shader.GlslParser.*;
import static top.mcfpp.language.shader.ShaderAnalysis.*;
import static top.mcfpp.language.shader.ShaderWorkspace.*;

public final class ShaderEditor {
    public record Highlight(int start, int end, String type) {}
    private final ShaderWorkspace workspace = new ShaderWorkspace();

    public void invalidate() { workspace.invalidate(); }

    public Document open(Path file, String text, Map<Path, String> unsaved, List<Path> roots, Path client) {
        var view = workspace.view(file, unsaved, roots, client);
        return view == null ? null : new Document(view, file, text);
    }

    public static final class Document {
        private final View view;
        private final ShaderAnalysis shader;
        private final PostEffectAnalysis effect;

        Document(View view, Path file, String text) {
            this.view = view;
            shader = view.kind() == Kind.EFFECT ? null : new ShaderAnalysis(view, file, text);
            effect = view.kind() == Kind.EFFECT ? new PostEffectAnalysis(view, file, text) : null;
        }

        public List<Proposal> completion(int offset, String locale) {
            return shader == null ? effect.completion(offset) : shader.completion(offset, locale);
        }

        public Information information(int offset, String locale) {
            return shader == null ? effect.information(offset) : shader.information(offset, locale);
        }

        public List<Highlight> highlights() {
            if (shader == null) return List.of();
            var result = new ArrayList<Highlight>();
            for (var token : shader.tokens()) {
                var type = switch (token.kind()) {
                    case NUMBER -> "number";
                    case COMMENT -> "comment";
                    case DIRECTIVE -> "macro";
                    case STRING -> "string";
                    case OPERATOR -> "operator";
                    case WORD -> builtInType(token.text()) ? "type" :
                            KEYWORDS.contains(token.text()) || QUALIFIERS.contains(token.text()) ? "keyword" : null;
                    default -> null;
                };
                if (type != null) result.add(new Highlight(token.start(), token.end(), type));
            }
            return result;
        }

        public List<Problem> diagnostics() {
            if (effect != null) {
                var problems = new ArrayList<>(effect.problems());
                if (view.version().isEmpty()) return problems;
                for (var pair : effect.pairs()) {
                    var vertex = ports(pair.vertex());
                    var fragment = ports(pair.fragment());
                    if (vertex == null || fragment == null) continue;
                    for (var problem : comparePorts(vertex, fragment, view.modern(), false)) {
                        problems.add(new Problem(pair.fragmentNode().start(), pair.fragmentNode().end(), problem.message()));
                    }
                }
                return problems;
            }
            var problems = new ArrayList<>(shader.diagnostics());
            if (view.version().isEmpty() || view.kind() != Kind.VERTEX && view.kind() != Kind.FRAGMENT) return problems;
            var counterparts = new LinkedHashSet<String>();
            boolean vertex = view.kind() == Kind.VERTEX;
            view.targets().forEach((asset, target) -> {
                if (kind(asset) != Kind.EFFECT) return;
                if (target.path() == null || target.entry() != null && target.path().getFileName().toString().endsWith(".jar")) {
                    for (var pair : view.vanilla().effects().getOrDefault(asset, List.of()))
                        addCounterpart(counterparts, vertex, pair.vertex(), pair.fragment());
                    return;
                }
                try {
                    var effectView = new View(view.version(), asset, Kind.EFFECT, view.targets(), view.unsaved(), view.vanilla());
                    var analysis = new PostEffectAnalysis(effectView, target.path(), target.read(view.unsaved()));
                    for (var pair : analysis.pairs()) addCounterpart(counterparts, vertex, pair.vertex(), pair.fragment());
                } catch (IOException ignored) {
                    // The resource index will refresh on the next file event.
                }
            });
            for (String name : counterparts) {
                var ports = ports(name);
                if (ports == null) continue;
                problems.addAll(vertex ? comparePorts(shader.ports(), ports, view.modern(), true)
                        : comparePorts(ports, shader.ports(), view.modern(), false));
            }
            return problems.stream().distinct().toList();
        }

        private void addCounterpart(Set<String> matches, boolean vertex, String vertexAsset, String fragmentAsset) {
            if (vertex && view.asset().equals(vertexAsset)) matches.add(fragmentAsset);
            else if (!vertex && view.asset().equals(fragmentAsset)) matches.add(vertexAsset);
        }

        private List<Port> ports(String asset) {
            if (asset.equals(view.asset()) && shader != null) return shader.ports();
            var target = view.targets().get(asset);
            if (target == null) return null;
            if (target.path() == null) {
                var vanilla = view.vanilla().shaders().get(asset);
                return vanilla == null ? null : vanilla.ports();
            }
            try {
                var stageView = new View(view.version(), asset, kind(asset), view.targets(), view.unsaved(), view.vanilla());
                return new ShaderAnalysis(stageView, target.path(), target.read(view.unsaved())).ports();
            } catch (IOException failure) {
                return null;
            }
        }
    }
}
