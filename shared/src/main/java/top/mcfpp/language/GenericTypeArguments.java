package top.mcfpp.language;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

/** Matches the result type of a callable against a known target type. */
public final class GenericTypeArguments {
    private GenericTypeArguments() {}

    public static Map<String, String> fromResult(String result, String expected, Set<String> parameters,
                                                  Map<String, String> bound) {
        return fromResult(result, expected, parameters, bound, (owner, field) -> null);
    }

    public static Map<String, String> fromResult(String result, String expected, Set<String> parameters,
                                                 Map<String, String> bound, BiFunction<String, String, String> member) {
        var bindings = new LinkedHashMap<>(bound);
        if (result == null || expected == null || parameters.isEmpty()) return bindings;
        return match(StructuralTypes.compact(result), StructuralTypes.compact(expected), parameters, bound, bindings, member)
                ? bindings : bound;
    }

    private static boolean match(String result, String expected, Set<String> parameters,
                                 Map<String, String> bound, Map<String, String> bindings,
                                 BiFunction<String, String, String> member) {
        if (expected.isEmpty() || Set.of("any", "object", "void").contains(expected)) return true;
        if (parameters.contains(result) && !bound.containsKey(result)) {
            String previous = bindings.putIfAbsent(result, expected);
            return previous == null || previous.equals(expected);
        }
        var fields = StructuralTypes.fields(result);
        if (fields != null) {
            var alternatives = StructuralTypes.components(expected, '|');
            if (alternatives.isEmpty()) alternatives = List.of(expected);
            for (var field : fields) {
                String name = top.mcfpp.syntax.IdentifierSyntax.canonicalName(field.name());
                var types = alternatives.stream().map(owner -> fieldType(owner, name, member))
                        .filter(java.util.Objects::nonNull).distinct().toList();
                if (types.isEmpty()) continue;
                String actual = types.size() == 1 ? types.getFirst() : String.join("|", types);
                if (types.size() > 1) actual = "(" + actual + ")";
                if (!match(field.type(), StructuralTypes.compact(actual), parameters, bound, bindings, member)) return false;
            }
            return true;
        }
        int open = result.indexOf('<');
        if (open < 0 || !result.endsWith(">") || !expected.endsWith(">")) return true;
        if (!expected.startsWith(result.substring(0, open + 1))) return true;
        List<String> formal = StructuralTypes.split(result.substring(open + 1, result.length() - 1), ',');
        List<String> actual = StructuralTypes.split(expected.substring(open + 1, expected.length() - 1), ',');
        if (formal.size() != actual.size()) return true;
        for (int index = 0; index < formal.size(); index++) {
            if (!match(formal.get(index), actual.get(index), parameters, bound, bindings, member)) return false;
        }
        return true;
    }

    private static String fieldType(String owner, String name, BiFunction<String, String, String> member) {
        var fields = StructuralTypes.fields(owner);
        if (fields == null) return member.apply(owner, name);
        return fields.stream().filter(field -> top.mcfpp.syntax.IdentifierSyntax.canonicalName(field.name()).equals(name))
                .map(StructuralTypes.Field::type).findFirst().orElse(null);
    }
}
