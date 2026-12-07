package top.mcfpp.intellij.lang;

import com.intellij.openapi.util.text.StringUtil;
import java.util.List;
import java.util.Locale;
import org.antlr.v4.runtime.CharStreams;
import top.mcfpp.antlr.mcfppLexer;
import top.mcfpp.language.StructuralTypes;

final class McfppLiteralTypes {
    private McfppLiteralTypes() {}

    record Scalar(String type, Object value) {}

    static Scalar scalar(String source) {
        String text = source.strip();
        if (text.equals("true") || text.equals("false")) return new Scalar("bool", Boolean.valueOf(text));
        if (text.isEmpty() || "'\"-0123456789".indexOf(text.charAt(0)) < 0) return null;
        var lexer = new mcfppLexer(CharStreams.fromString(text));
        lexer.removeErrorListeners();
        var token = lexer.nextToken();
        boolean negative = token.getType() == mcfppLexer.SUB;
        if (negative) token = lexer.nextToken();
        String spelling = token.getText();
        if (!text.equals((negative ? "-" : "") + spelling) || lexer.nextToken().getType() != mcfppLexer.EOF) return null;
        try {
            return switch (token.getType()) {
                case mcfppLexer.LineString -> negative ? null : new Scalar("string", StringUtil.unescapeStringCharacters(
                        spelling.substring(1, spelling.length() - 1).replace("\\${", "${")));
                case mcfppLexer.NBTByte -> new Scalar("byte", Byte.valueOf(text.substring(0, text.length() - 1)));
                case mcfppLexer.NBTShort -> new Scalar("short", Short.valueOf(text.substring(0, text.length() - 1)));
                case mcfppLexer.NBTInt -> new Scalar("int", Integer.valueOf(text));
                case mcfppLexer.NBTLong -> new Scalar("long", Long.valueOf(text.substring(0, text.length() - 1)));
                case mcfppLexer.NBTFloat, mcfppLexer.FloatConstant -> {
                    if (text.toLowerCase(Locale.ROOT).endsWith("f")) yield new Scalar("float", Float.valueOf(text));
                    yield new Scalar("double", Double.valueOf(text));
                }
                case mcfppLexer.NBTDouble -> new Scalar("double", Double.valueOf(text));
                default -> null;
            };
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    static List<String> alternatives(String type) {
        String base = type.endsWith("?") ? type.substring(0, type.length() - 1).strip() : type;
        var components = StructuralTypes.split(base, '|');
        if (components.size() > 1) return components.stream().flatMap(part -> alternatives(part).stream()).toList();
        if (base.startsWith("(") && top.mcfpp.language.MemberExpressions.endsAtCall(base, 0))
            return alternatives(base.substring(1, base.length() - 1).strip());
        return List.of(base);
    }

    static String valueSpelling(String source) {
        String decimal = unsuffixedDecimal(source);
        if (decimal != null) return decimal + "f";
        return scalar(source) == null ? null : source;
    }

    static String contextualDecimal(String expected, String source) {
        String decimal = unsuffixedDecimal(source);
        if (decimal == null) return null;
        var literal = scalar(decimal);
        return alternatives(expected).stream().anyMatch(member -> literal.equals(scalar(member))) ? decimal : null;
    }

    private static String unsuffixedDecimal(String source) {
        String text = source.strip();
        boolean negative = false;
        while (true) {
            if (text.startsWith("(") && text.endsWith(")")) {
                text = text.substring(1, text.length() - 1).strip();
            } else if (text.startsWith("-") && !negative) {
                negative = true;
                text = text.substring(1).stripLeading();
            } else break;
        }
        if (text.isEmpty() || "0123456789".indexOf(text.charAt(0)) < 0 ||
                "dDfF".indexOf(text.charAt(text.length() - 1)) >= 0 ||
                text.indexOf('.') < 0 && text.indexOf('e') < 0 && text.indexOf('E') < 0) return null;
        String decimal = negative ? "-" + text : text;
        var literal = scalar(decimal);
        return literal != null && literal.value instanceof Double value && Double.isFinite(value) ? decimal : null;
    }

    static String scalarBase(String type) {
        if (type == null) return null;
        var alternatives = alternatives(type);
        var first = scalar(alternatives.getFirst());
        if (first != null && alternatives.stream().allMatch(part -> {
            var item = scalar(part);
            return item != null && item.type.equals(first.type);
        })) return first.type;
        return type;
    }
}
