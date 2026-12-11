package top.mcfpp.language;

import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.tree.ParseTree;
import top.mcfpp.antlr.mcfppLexer;
import top.mcfpp.antlr.mcfppParser;
import top.mcfpp.antlr.mcfppParserBaseVisitor;
import top.mcfpp.language.AnnotationCatalog.Entry;
import top.mcfpp.language.AnnotationCatalog.Target;
import top.mcfpp.syntax.SourceParser;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Annotation uses are read from the same grammar as the compiler. Offsets are UTF-16. */
public final class AnnotationSyntax {
    public record Argument(String type, String literal) {}
    public record Use(String name, int start, int end, int nameEnd, Target target, String parameterType,
                      boolean repeated, List<Argument> arguments, int manualFunctionOffset) {}
    public record Issue(int start, int end, String message, boolean unresolvedName) {
        public Issue(int start, int end, String message) {
            this(start, end, message, false);
        }
    }
    public record Document(String namespace, List<AnnotationCatalog.Import> imports, List<Use> uses, List<Issue> parseIssues) {
        public Use nameAt(int offset) {
            return uses.stream().filter(use -> use.start() <= offset && offset <= use.nameEnd()).findFirst().orElse(null);
        }
    }

    private static final Set<String> NON_STRING_TYPES = Set.of("int", "bool", "byte", "short", "long", "float", "double",
            "text", "selector", "entity", "nbt", "any", "void", "type", "Type", "object", "ByteArray", "IntArray", "LongArray");

    private AnnotationSyntax() {}

    public static Document parse(String source) {
        if (source.indexOf('@') < 0) return new Document(null, List.of(), List.of(), List.of());
        var lexer = new mcfppLexer(CharStreams.fromString(source));
        lexer.removeErrorListeners();
        var parsed = SourceParser.parse(new CommonTokenStream(lexer), SourceParser.Mode.EDITOR);
        var document = fromTree(source, parsed.root());
        var issues = new ArrayList<Issue>();
        for (var problem : parsed.problems()) {
            int start = problem.span().start();
            int end = problem.span().end();
            if (document.uses().stream().anyMatch(use -> use.start() <= start && start <= use.end()) ||
                    AnnotationEditorSites.argumentsAt(source, start) != null ||
                    problem.message().equals("Expected ')' after annotation arguments")) {
                int visibleStart = start == end && start > 0 ? Character.offsetByCodePoints(source, start, -1) : start;
                issues.add(new Issue(visibleStart, end, problem.message()));
            }
        }
        return new Document(document.namespace(), document.imports(), document.uses(), issues);
    }

    public static Document fromTree(String source, mcfppParser.CompilationUnitContext tree) {
        if (tree == null) return new Document(null, List.of(), List.of(), List.of());
        var namespace = tree.namespaceDeclaration();
        var imports = new ArrayList<AnnotationCatalog.Import>();
        for (var declaration : tree.importDeclaration()) {
            if (declaration.importType() == null || declaration.importType().namespacePath() == null) continue;
            String owner = declaration.importType().namespacePath().getText();
            String spelling = declaration.importType().getText();
            if (spelling.length() <= owner.length() + 1) continue;
            String name = spelling.substring(owner.length() + 1);
            String alias = declaration.AS() == null || declaration.Identifier().isEmpty() ? null : declaration.Identifier(0).getText();
            imports.add(new AnnotationCatalog.Import(owner, name, alias));
        }
        var collector = new Collector(new Offsets(source));
        collector.visit(tree);
        return new Document(namespace == null || namespace.namespacePath() == null ? null : namespace.namespacePath().getText(),
                List.copyOf(imports), List.copyOf(collector.uses), List.of());
    }

    public static List<Issue> issues(Document document, Map<String, Entry> visible, boolean catalogComplete) {
        var issues = new ArrayList<>(document.parseIssues());
        for (var use : document.uses()) {
            var descriptor = AnnotationCatalog.resolve(visible, use.name(), use.target());
            String message = null;
            if (descriptor == null) {
                if (catalogComplete || use.target() == Target.PARAMETER) {
                    issues.add(new Issue(use.start() + 1, use.nameEnd(), "Unknown annotation '@" + use.name() + "'", true));
                }
                continue;
            } else if (use.target() == null || !descriptor.accepts(use.target())) {
                message = "@" + use.name() + " is not allowed on " + targetName(use.target());
            } else if (descriptor.unique() && use.repeated()) {
                message = "Duplicate @" + use.name() + " annotation";
            } else if (isManualRun(descriptor) && use.manualFunctionOffset() < 0) {
                message = "@Run requires a top-level void function with no generic, value or context parameters";
            } else if (descriptor.parameterType() != null && !descriptor.parameterType().equals(use.parameterType()) &&
                    use.parameterType() != null && (NON_STRING_TYPES.contains(use.parameterType()) ||
                    use.parameterType().contains("<") || use.parameterType().startsWith("("))) {
                message = "@" + use.name() + " requires a " + descriptor.parameterType() + " parameter";
            } else if (descriptor.signatures() != null && !descriptor.signatures().isEmpty() &&
                    descriptor.signatures().stream().noneMatch(signature -> matches(use.arguments(), signature))) {
                var expected = descriptor.signatures().stream().map(signature -> descriptor.signature(use.name(), signature)).toList();
                message = "Invalid arguments for @" + use.name() + ". Expected " + String.join(" or ", expected);
            }
            if (message != null) issues.add(new Issue(use.start(), use.nameEnd(), message));
        }
        return List.copyOf(issues);
    }

    public static boolean isManualRun(Entry entry) {
        return entry != null && entry.namespace().equals("mcfpp.lang") && entry.name().equals("Run");
    }

    private static String targetName(Target target) {
        if (target == null) return "this declaration";
        return switch (target) {
            case PARAMETER -> "a parameter";
            case FUNCTION, TEST_FUNCTION -> "this function";
            case DATA, NAMED_DATA -> "a data declaration";
            case FIELD -> "a field";
        };
    }

    private static boolean matches(List<Argument> arguments, List<AnnotationCatalog.Parameter> parameters) {
        if (arguments.size() != parameters.size()) return false;
        for (int index = 0; index < arguments.size(); index++) {
            var argument = arguments.get(index);
            var parameter = parameters.get(index);
            if (argument.type().equals("expression")) continue;
            if (!parameter.type().equals("any") && !parameter.type().equals(argument.type())) return false;
            if ("resourceKind".equals(parameter.values()) &&
                    (argument.literal() == null || !AnnotationCatalog.validResourceKind(argument.literal()))) return false;
        }
        return true;
    }

    private static final class Collector extends mcfppParserBaseVisitor<Void> {
        private final Offsets offsets;
        private final List<Use> uses = new ArrayList<>();

        private Collector(Offsets offsets) { this.offsets = offsets; }

        @Override public Void visitCompilationUnit(mcfppParser.CompilationUnitContext ctx) {
            Target target = null;
            int manualFunctionOffset = -1;
            var seen = new HashSet<String>();
            for (var wrapper : ctx.typeDeclaration().reversed()) {
                var declaration = wrapper.declarations();
                if (declaration == null) continue;
                var annotation = declaration.annotation();
                if (annotation != null) {
                    if (annotation.id != null) add(annotation, target, null, !seen.add(annotation.id.getText()), manualFunctionOffset);
                    continue;
                }
                seen.clear();
                manualFunctionOffset = -1;
                if (declaration.templateDeclaration() != null || declaration.objectTemplateDeclaration() != null) target = Target.NAMED_DATA;
                else if (declaration.functionDeclaration() != null) {
                    var header = declaration.functionDeclaration().functionDeclarationPart();
                    target = testFunction(header) ? Target.TEST_FUNCTION : Target.FUNCTION;
                    if (target == Target.TEST_FUNCTION && header.contextParameters() == null && header.Identifier() != null)
                        manualFunctionOffset = offsets.at(header.Identifier().getSymbol().getStartIndex());
                } else target = null;
            }
            return visitChildren(ctx);
        }

        @Override public Void visitTemplateBody(mcfppParser.TemplateBodyContext ctx) {
            Target target = null;
            for (var wrapper : ctx.templateMemberDeclaration().reversed()) {
                var member = wrapper.templateMember();
                if (member == null) continue;
                if (member.annotation() != null) add(member.annotation(), target, null, false);
                else if (member.templateFieldDeclaration() != null) target = Target.FIELD;
                else if (member.templateDeclaration() != null) target = Target.NAMED_DATA;
                else if (member.templateFunctionDeclaration() != null) target = Target.FUNCTION;
                else target = null;
            }
            return visitChildren(ctx);
        }

        @Override public Void visitParameter(mcfppParser.ParameterContext ctx) {
            var seen = new HashSet<String>();
            for (var annotation : ctx.annotation()) {
                if (annotation.id != null) add(annotation, Target.PARAMETER,
                        ctx.type() == null ? null : ctx.type().getText(), !seen.add(annotation.id.getText()));
            }
            return visitChildren(ctx);
        }

        private void add(mcfppParser.AnnotationContext ctx, Target target, String parameterType, boolean duplicate) {
            add(ctx, target, parameterType, duplicate, -1);
        }

        private void add(mcfppParser.AnnotationContext ctx, Target target, String parameterType, boolean duplicate, int manualFunctionOffset) {
            if (ctx.id == null || ctx.id.getStartIndex() < 0) return;
            var args = ctx.annotationArgs();
            var expressions = args == null ? null : args.expressionList();
            List<Argument> arguments = expressions == null ? List.of() :
                    expressions.expression().stream().map(AnnotationSyntax::argument).toList();
            int start = offsets.at(ctx.start.getStartIndex());
            int nameEnd = offsets.at(ctx.id.getStopIndex() + 1);
            int end = ctx.stop == null ? nameEnd : Math.max(nameEnd, offsets.at(ctx.stop.getStopIndex() + 1));
            uses.add(new Use(ctx.id.getText(), start, end, nameEnd, target, parameterType, duplicate, arguments, manualFunctionOffset));
        }
    }

    public static mcfppParser.ValueContext literalValue(mcfppParser.ExpressionContext expression) {
        ParseTree node = expression;
        while (node != null) {
            if (node instanceof mcfppParser.ValueContext literal) return literal;
            node = node.getChildCount() == 1 ? node.getChild(0) : null;
        }
        return null;
    }

    private static Argument argument(mcfppParser.ExpressionContext expression) {
        var value = literalValue(expression);
        if (value == null) return new Argument("expression", null);
        if (value.LineString() != null) {
            var token = value.LineString().getText();
            return new Argument("string", token.length() < 2 ? null : token.substring(1, token.length() - 1));
        }
        if (value.multiLineStringLiteral() != null) {
            boolean interpolated = value.multiLineStringLiteral().multiLineStringContent().stream()
                    .anyMatch(part -> part.multiLineStringExpression() != null);
            return new Argument(interpolated ? "expression" : "string", null);
        }
        var nbt = value.nbtValue();
        if (nbt != null) {
            if (nbt.nbtBool() != null) return new Argument("bool", null);
            if (nbt.nbtByte() != null) return new Argument("byte", null);
            if (nbt.nbtShort() != null) return new Argument("short", null);
            if (nbt.nbtInt() != null) return new Argument("int", null);
            if (nbt.nbtLong() != null) return new Argument("long", null);
            if (nbt.nbtFloat() != null) return new Argument("float", null);
            if (nbt.nbtDouble() != null) return new Argument("double", null);
            if (nbt.nbtCompound() != null) return new Argument("object", null);
        }
        return new Argument("any", null);
    }

    private static boolean testFunction(mcfppParser.FunctionDeclarationPartContext header) {
        if (header == null || header.functionParams() == null) return false;
        var params = header.functionParams();
        return params.readOnlyParams() == null && params.normalParams() != null && params.normalParams().parameterList() == null &&
                (header.functionReturnType() == null || header.functionReturnType().VOID() != null);
    }

    private static final class Offsets {
        private final int[] utf16;
        private Offsets(String text) {
            int count = text.codePointCount(0, text.length());
            if (count == text.length()) utf16 = null;
            else {
                utf16 = new int[count + 1];
                for (int i = 0; i < count; i++) utf16[i + 1] = utf16[i] + Character.charCount(text.codePointAt(utf16[i]));
            }
        }

        private int at(int index) { return utf16 == null ? Math.max(0, index) : utf16[Math.clamp(index, 0, utf16.length - 1)]; }
    }
}
