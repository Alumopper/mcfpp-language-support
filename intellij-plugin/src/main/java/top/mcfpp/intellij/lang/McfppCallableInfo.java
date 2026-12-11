package top.mcfpp.intellij.lang;

import com.intellij.openapi.util.TextRange;
import org.jetbrains.annotations.NotNull;
import top.mcfpp.language.GenericTypeArguments;
import top.mcfpp.language.MemberExpressions;
import top.mcfpp.language.StructuralTypes;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;

record McfppCallableInfo(@NotNull String signature, @NotNull List<TextRange> parameters) {
    private List<String> readOnlyDeclarations() {
        int start = McfppTypes.genericOffset(signature);
        int end = parameterOpen(signature);
        if (start < 0 || end <= start) return List.of();
        String suffix = signature.substring(start + 1, end).stripTrailing();
        return suffix.endsWith(">") ? StructuralTypes.split(suffix.substring(0, suffix.length() - 1), ',') : List.of();
    }

    static String resultOf(McfppFileModel model, String expression, String owner, String expected,
                           Function<String, String> argumentType) {
        return resultOf(model, expression, owner, expected, argumentType, (type, member) -> null);
    }

    static String resultOf(McfppFileModel model, String expression, String owner, String expected,
                           Function<String, String> argumentType, BiFunction<String, String, String> memberType) {
        if (!expression.endsWith(")")) return null;
        var tokens = McfppTokenScanner.lex(expression).tokens();
        if (tokens.size() < 3 || tokens.getFirst().type() != McfppTokenTypes.IDENTIFIER) return null;
        int open = parameterOpen(expression);
        if (!MemberExpressions.endsAtCall(expression, open)) return null;
        String name = tokens.getFirst().name();
        String generic = expression.substring(tokens.getFirst().end(), open).strip();
        if (!generic.isEmpty() && (!generic.startsWith("<") || !generic.endsWith(">"))) return null;
        var explicit = generic.isEmpty() ? List.<String>of() : StructuralTypes.split(generic.substring(1, generic.length() - 1), ',');
        var actuals = StructuralTypes.split(expression.substring(open + 1, expression.length() - 1).strip(), ',');
        var returns = model.symbols().stream().filter(symbol -> symbol.kind() == McfppSymbolKind.FUNCTION &&
                        symbol.name().equals(name) && Objects.equals(owner, symbol.owner()))
                .map(McfppCallableInfo::from)
                .filter(info -> actuals.size() <= info.parameters.size())
                .map(info -> info.boundResult(explicit, actuals, expected, argumentType, memberType))
                .distinct().limit(2).toList();
        return returns.size() == 1 ? returns.getFirst() : null;
    }

    private String boundResult(List<String> explicit, List<String> actuals, String expected,
                               Function<String, String> argumentType, BiFunction<String, String, String> memberType) {
        var required = new java.util.LinkedHashSet<String>();
        var bound = new LinkedHashMap<String, String>();
        var defaults = new LinkedHashMap<String, String>();
        var readOnly = readOnlyDeclarations();
        if (readOnly.isEmpty()) return returnType();
        for (int index = 0; index < readOnly.size(); index++) {
            String[] parts = readOnly.get(index).split("=", 2);
            String declaration = parts[0].strip();
            int colon = McfppTypes.annotationOffset(declaration);
            if (colon >= 0 && !declaration.substring(colon + 1).strip().equals("type")) continue;
            String name = (colon < 0 ? declaration : declaration.substring(0, colon)).strip();
            if (!McfppNames.isIdentifier(name)) continue;
            name = McfppNames.canonical(name);
            required.add(name);
            if (index < explicit.size()) bound.put(name, explicit.get(index));
            if (parts.length == 2) defaults.put(name, parts[1].strip());
        }
        for (int index = 0; index < actuals.size(); index++) {
            String parameter = McfppParameterSyntax.declaration(parameters.get(index).substring(signature)).text();
            int colon = McfppTypes.annotationOffset(parameter);
            if (colon < 0) continue;
            String actual = argumentType.apply(actuals.get(index));
            String formalType = McfppTypes.typeText(parameter.substring(colon + 1));
            if (formalType != null && formalType.endsWith("?")) {
                if ("null".equals(actual)) continue;
                formalType = formalType.substring(0, formalType.length() - 1).stripTrailing();
                if (actual != null && actual.endsWith("?")) actual = actual.substring(0, actual.length() - 1).stripTrailing();
            }
            if (actual != null) bound.putAll(GenericTypeArguments.fromResult(formalType,
                    McfppLiteralTypes.scalarBase(actual), required, bound, memberType));
        }
        String result = returnType();
        bound.putAll(GenericTypeArguments.fromResult(result, expected, required, bound, memberType));
        defaults.forEach(bound::putIfAbsent);
        return McfppTemplateLiterals.substitute(result, bound);
    }

    String returnType() {
        int open = parameterOpen(signature);
        int close = open < 0 ? -1 : matchingParenthesis(signature, open);
        if (close < 0) return "void";
        String tail = signature.substring(close + 1).strip();
        if (!tail.startsWith(":")) return "void";
        String result = tail.substring(1).strip();
        var tokens = McfppTokenScanner.lex(result).tokens();
        if (tokens.size() > 2 && tokens.getFirst().type() == McfppTokenTypes.IDENTIFIER
                && tokens.get(1).text().equals("is")) return "bool";
        return result;
    }
    static @NotNull McfppCallableInfo from(@NotNull McfppSymbol symbol) {
        return fromSignature(symbol.signature());
    }

    static @NotNull McfppCallableInfo implicitConstructor(@NotNull String typeName) {
        return new McfppCallableInfo(typeName + "()", List.of());
    }

    static @NotNull McfppCallableInfo fromSignature(@NotNull String signature) {
        int open = parameterOpen(signature);
        if (open < 0) return new McfppCallableInfo(signature, List.of());
        int close = matchingParenthesis(signature, open);
        if (close < 0) close = signature.length();

        List<TextRange> ranges = new ArrayList<>();
        int segmentStart = open + 1;
        int parentheses = 0;
        int brackets = 0;
        int braces = 0;
        int angles = 0;
        for (var token : McfppTokenScanner.lex(signature.substring(open + 1, close)).tokens()) {
            switch (token.text()) {
                case "(" -> parentheses++;
                case ")" -> parentheses--;
                case "[" -> brackets++;
                case "]" -> brackets--;
                case "{" -> braces++;
                case "}" -> braces--;
                case "<" -> angles++;
                case ">" -> { if (angles > 0) angles--; }
                case "," -> {
                    if (parentheses == 0 && brackets == 0 && braces == 0 && angles == 0) {
                        addParameter(signature, ranges, segmentStart, open + 1 + token.start());
                        segmentStart = open + 1 + token.end();
                    }
                }
                default -> { }
            }
        }
        addParameter(signature, ranges, segmentStart, close);
        return new McfppCallableInfo(signature, List.copyOf(ranges));
    }

    private static void addParameter(String signature, List<TextRange> ranges, int start, int end) {
        while (start < end && Character.isWhitespace(signature.charAt(start))) start++;
        while (end > start && Character.isWhitespace(signature.charAt(end - 1))) end--;
        if (start < end) ranges.add(new TextRange(start, end));
    }

    private static int parameterOpen(String signature) {
        int function = signature.indexOf("func ");
        int start = function < 0 ? 0 : function + 5;
        int angles = 0;
        for (var token : McfppTokenScanner.lex(signature.substring(start)).tokens()) {
            if ("<".equals(token.text())) angles++;
            else if (">".equals(token.text())) angles--;
            else if (angles == 0 && "(".equals(token.text())) return start + token.start();
        }
        return -1;
    }

    private static int matchingParenthesis(String signature, int open) {
        int depth = 0;
        for (var token : McfppTokenScanner.lex(signature.substring(open)).tokens()) {
            if ("(".equals(token.text())) depth++;
            else if (")".equals(token.text()) && --depth == 0) return open + token.start();
        }
        return -1;
    }
}
