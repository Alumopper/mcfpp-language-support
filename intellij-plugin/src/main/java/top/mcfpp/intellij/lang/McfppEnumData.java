package top.mcfpp.intellij.lang;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import top.mcfpp.language.StructuralTypes;

final class McfppEnumData {
    private McfppEnumData() {}

    static String spelling(McfppSymbol symbol) {
        String prefix = symbol.namespace().isEmpty() ? "" : symbol.namespace() + ":";
        return prefix + McfppNames.spelling(symbol.name());
    }

    static String type(List<McfppSymbol> members, Set<McfppSymbol> active,
                       BiFunction<String, Integer, String> infer, Function<String, String> widen) {
        var types = new LinkedHashSet<String>();
        for (McfppSymbol member : members) {
            if (!active.add(member)) return null;
            try {
                String signature = member.signature();
                int equals = McfppTypes.assignmentOffset(signature);
                String type = equals < 0 ? "string" :
                        expression(signature.substring(equals + 1).strip(), member.nameOffset(), infer, widen);
                if (type == null || type.equals("any") || type.equals("null")) return null;
                types.add(type);
            } finally {
                active.remove(member);
            }
        }
        return union(types);
    }

    private static String expression(String text, int offset, BiFunction<String, Integer, String> infer,
                                     Function<String, String> widen) {
        if (text.startsWith("(") && top.mcfpp.language.MemberExpressions.endsAtCall(text, 0))
            return expression(text.substring(1, text.length() - 1).strip(), offset, infer, widen);
        if (text.startsWith("[") && text.endsWith("]")) {
            var types = new LinkedHashSet<String>();
            for (String item : StructuralTypes.split(text.substring(1, text.length() - 1), ',')) {
                String type = expression(item, offset, infer, widen);
                if (type == null) return "list<nbt>";
                types.add(type);
            }
            String type = union(types);
            return "list<" + (type == null ? "nbt" : type) + ">";
        }
        var tokens = McfppTokenScanner.lex(text).tokens();
        int depth = 0;
        McfppTokenScanner.Token operator = null;
        for (var token : tokens) {
            switch (token.text()) {
                case "(", "[", "{" -> depth++;
                case ")", "]", "}" -> depth--;
                case "as" -> {
                    if (depth == 0) return McfppTypes.typeText(text.substring(token.end()));
                }
                default -> { }
            }
            if (depth == 0 && token.start() > 0 && precedence(token.text()) > 0 &&
                    (operator == null || precedence(token.text()) <= precedence(operator.text()))) operator = token;
        }
        String type = infer.apply(text, offset);
        if (type != null) return widen.apply(type);
        if (operator == null) {
            if (text.startsWith("-")) {
                String operand = expression(text.substring(1).strip(), offset, infer, widen);
                if (operand != null && NUMERIC_TYPES.contains(operand)) return operand;
            }
            return null;
        }
        String left = expression(text.substring(0, operator.start()).strip(), offset, infer, widen);
        String right = expression(text.substring(operator.end()).strip(), offset, infer, widen);
        if (left == null || right == null) return null;
        if (precedence(operator.text()) == 1) return "bool";
        if ("+".equals(operator.text()) && "string".equals(left) && "string".equals(right)) return "string";
        int leftRank = NUMERIC_TYPES.indexOf(left);
        int rightRank = NUMERIC_TYPES.indexOf(right);
        return Math.min(leftRank, rightRank) < 0 ? null : NUMERIC_TYPES.get(Math.max(leftRank, rightRank));
    }

    private static final List<String> NUMERIC_TYPES = List.of("byte", "short", "int", "long", "float", "double");

    private static int precedence(String operator) {
        return switch (operator) {
            case "==", "!=", "<", ">", "<=", ">=", "&&", "||" -> 1;
            case "+", "-" -> 2;
            case "*", "/", "%" -> 3;
            default -> 0;
        };
    }

    private static String union(Set<String> types) {
        if (types.isEmpty()) return null;
        if (types.size() == 1) return types.iterator().next();
        return "(" + String.join(" | ", types) + ")";
    }
}
