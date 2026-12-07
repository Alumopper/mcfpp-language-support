package top.mcfpp.intellij.lang;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Reference operations generated from the same definitions the compiler uses. */
final class McfppAddressMembers {
    private static final Set<String> OWNERS = Set.of("NBTRef", "NBTView", "ScoreRef");
    private static final Set<String> OPERATIONS = Set.of("path", "view", "set", "tryRead");
    private static final List<Member> MEMBERS = load();

    private McfppAddressMembers() {}

    private record Catalogue(Member[] members) {}

    record Member(String caller, String name, List<String> typeParameters, List<String> receiverParameters,
                  List<String> normalParams, List<String> parameterNames, String returnType, String documentation) {
        String instantiate(String type, String receiverArgument, String typeArgument) {
            if (receiverArgument != null && !receiverParameters.isEmpty()) {
                type = substitute(type, receiverParameters.getFirst(), receiverArgument);
            }
            if (typeArgument != null && typeParameters.size() == 1) {
                type = substitute(type, typeParameters.getFirst(), typeArgument);
            }
            return type;
        }

        private static String substitute(String type, String parameter, String argument) {
            return type.replaceAll("\\b" + Pattern.quote(parameter) + "\\b",
                    java.util.regex.Matcher.quoteReplacement(argument));
        }

        String parameters(String receiverArgument) {
            var result = new java.util.ArrayList<String>();
            for (int i = 0; i < normalParams.size(); i++) {
                String name = i < parameterNames.size() ? parameterNames.get(i) : "";
                result.add((name.isEmpty() ? "arg" + i : name) + ": " + instantiate(normalParams.get(i), receiverArgument, null));
            }
            return String.join(", ", result);
        }

        String genericParameters() {
            return typeParameters.isEmpty() ? "" : "<" + String.join(", ", typeParameters) + ">";
        }
    }

    static List<Member> members(String type) {
        if (type == null) return List.of();
        int generic = type.indexOf('<');
        String owner = (generic < 0 ? type : type.substring(0, generic)).strip();
        return MEMBERS.stream().filter(member -> member.caller().equals(owner)).toList();
    }

    static Member member(String type, String name) {
        return members(type).stream().filter(member -> name.equals(member.name())).findFirst().orElse(null);
    }

    static String source() {
        StringBuilder source = new StringBuilder();
        for (String owner : OWNERS) {
            var members = members(owner);
            if (members.isEmpty()) continue;
            source.append("\ndata ").append(sourceOwner(owner));
            var receiverParameters = members.getFirst().receiverParameters();
            if (!receiverParameters.isEmpty()) source.append('<').append(String.join(", ", receiverParameters)).append('>');
            source.append(" {\n");
            for (Member member : members) {
                if (member.documentation() != null && !member.documentation().isBlank()) {
                    member.documentation().lines().forEach(line -> source.append("    /// ").append(line).append('\n'));
                }
                source.append("    func ").append(McfppNames.spelling(member.name())).append(member.genericParameters())
                        .append("(").append(member.parameters(null)).append("): ").append(member.returnType()).append(" {}\n");
            }
            source.append("}\n");
        }
        return source.toString();
    }

    static String sourceOwner(String owner) {
        return "Builtin" + owner;
    }

    private static List<Member> load() {
        try (var input = McfppAddressMembers.class.getResourceAsStream("/editor/value-members.json")) {
            if (input == null) return List.of();
            var catalogue = new Gson().fromJson(new InputStreamReader(input, StandardCharsets.UTF_8), Catalogue.class);
            if (catalogue == null || catalogue.members() == null) return List.of();
            return Arrays.stream(catalogue.members()).filter(member ->
                    OWNERS.contains(member.caller()) && OPERATIONS.contains(member.name())).toList();
        } catch (IOException | JsonParseException ignored) {
            return List.of();
        }
    }
}
