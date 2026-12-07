package top.mcfpp.language;

import java.util.List;
import java.util.regex.Pattern;

/** The editor-facing spelling and operations of the compiler's fixed-size NBT vectors. */
public record VectorTypes(int dimension, boolean floating) {
    private static final Pattern TYPE = Pattern.compile("(i|f)?vec([0-9]+)");
    private static final Pattern CONSTRUCTOR = Pattern.compile("^((?:i|f)?vec[0-9]+)\\s*\\(");
    private static final List<String> LEGACY = List.of("ivec2", "ivec3", "ivec4", "vec2", "vec3", "vec4");
    private static final List<String> NATIVE = List.of("ivec2", "ivec3", "ivec4", "fvec2", "fvec3", "fvec4", "vec2", "vec3", "vec4");
    private static final List<String> CONSTRUCTORS = NATIVE.subList(0, 6);
    public static final String LENGTH_DOCUMENTATION = "Euclidean length of the vector. Requires Minecraft 26.3 or later.";

    public static boolean isSpelling(String text) {
        return text != null && TYPE.matcher(text).matches();
    }

    public static VectorTypes parse(String text) {
        if (text == null) return null;
        var match = TYPE.matcher(text.strip());
        if (!match.matches()) return null;
        try {
            int size = Integer.parseInt(match.group(2));
            return size > 0 ? new VectorTypes(size, "f".equals(match.group(1))) : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static boolean nativeOperations(String version) {
        // Match the compiler's current number-provider target.
        return "26.3".equals(version);
    }

    public static List<String> typeSuggestions(String version) {
        return nativeOperations(version) ? NATIVE : LEGACY;
    }

    public static List<String> constructorSuggestions(String version) {
        return nativeOperations(version) ? CONSTRUCTORS : List.of();
    }

    public String typeName() {
        return (floating ? "fvec" : "ivec") + dimension;
    }

    public String component() {
        return floating ? "float" : "int";
    }

    public boolean acceptsScalar(String type) {
        return "int".equals(type) || floating && "float".equals(type);
    }

    public String signature(String spelling) {
        var parameters = new java.util.StringJoiner(", ");
        for (int index = 1; index <= Math.min(dimension, 32); index++)
            parameters.add("component" + index + ": " + component());
        if (dimension > 32) parameters.add("…");
        return spelling + "(" + parameters + "): " + typeName();
    }

    public static String constructorResult(String expression) {
        String text = expression.strip();
        var match = CONSTRUCTOR.matcher(text);
        if (!match.find() || !MemberExpressions.endsAtCall(text, match.end() - 1)) return null;
        var vector = parse(match.group(1));
        return vector == null ? null : vector.typeName();
    }

    public static String binary(String operator, String left, String right) {
        var first = parse(left);
        var second = parse(right);
        if (first != null && second != null) {
            if (!first.equals(second)) return null;
            return switch (operator) {
                case "+", "-" -> first.typeName();
                case "==", "!=" -> "bool";
                default -> null;
            };
        }
        if (first != null && first.acceptsScalar(right) && ("*".equals(operator) || "/".equals(operator)))
            return first.typeName();
        return second != null && second.acceptsScalar(left) && "*".equals(operator) ? second.typeName() : null;
    }
}
