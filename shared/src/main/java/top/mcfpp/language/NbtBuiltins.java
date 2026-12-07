package top.mcfpp.language;

import java.util.List;

/** Editor signatures for NBT operations implemented by the compiler's native provider. */
public final class NbtBuiltins {
    private NbtBuiltins() {}

    public static final String SOURCE_OWNER = "NBTValue";
    public static final String REFERENCE_SOURCE_OWNER = "NBTAddress";
    private static final String HOST_SOURCE_OWNER = "NBTAddressHost";
    private static final java.util.regex.Pattern DAT = java.util.regex.Pattern.compile("(?s)^dat\\s*(?:<(.+)>)?\\s*\\(\\s*\\)$");
    public static final List<EntityBuiltins.Member> MEMBERS = List.of(new EntityBuiltins.Member(
            "merge", "nbt", null, true, "func merge(d: nbt): nbt",
            "Returns an independent compound copy. Recursively merges d over the receiver; " +
                    "values from d override existing values. Requires one compound NBT argument."));
    private static final List<EntityBuiltins.Member> REFERENCE_MEMBERS = List.of(
            new EntityBuiltins.Member("copyFrom", "void", null, true, "func copyFrom(source: NBTRef<T>): void",
                    "Copies a value from another NBT address of the same type when the source exists."),
            new EntityBuiltins.Member("remove", "void", null, true, "func remove(): void",
                    "Removes data at this NBT address. A missing path has no effect."));
    private static final java.util.regex.Pattern REFERENCE_FACTORY = java.util.regex.Pattern.compile(
            "^(?:[\\w.]+:)?(scoreRef|blockAt|nbt(?:Storage|Block|Entity)Ref)\\s*(?=[<(])");

    public static EntityBuiltins.Member datMember(String type) {
        return new EntityBuiltins.Member("dat", type, null, true,
                "func dat<S>(): NBTView<S>", "Uses the selected NBT schema or the address host's default.");
    }

    public static boolean isDatHost(String type) {
        return EntityBuiltins.isEntity(type) || EntityBuiltins.isEntityRef(type) ||
                List.of("Storage", "BlockRef").contains(EntityBuiltins.simple(type));
    }

    public static String datType(String type, List<String> explicit, String expected, String defaultView) {
        if (!isDatHost(type) || explicit.size() > 1) return null;
        if (!explicit.isEmpty()) return "NBTView<" + explicit.getFirst().strip() + ">";
        String inferred = GenericTypeArguments.fromResult("NBTView<S>", expected, java.util.Set.of("S"), java.util.Map.of()).get("S");
        return inferred == null ? defaultView : "NBTView<" + inferred + ">";
    }

    public static String datCallType(String expression, String owner, String expected, String defaultView) {
        var match = DAT.matcher(expression.strip());
        if (!match.matches()) return null;
        String schema = match.group(1);
        return datType(owner, schema == null ? List.of() : List.of(schema), expected, defaultView);
    }

    public static List<EntityBuiltins.Member> members(String type) {
        String owner = sourceOwner(type);
        if (SOURCE_OWNER.equals(owner)) return MEMBERS;
        if (HOST_SOURCE_OWNER.equals(owner)) return List.of(datMember("NBTView<nbt>"));
        if (!REFERENCE_SOURCE_OWNER.equals(owner)) return List.of();
        String referenceType = "NBTRef" + type.substring(type.indexOf('<')).strip();
        return REFERENCE_MEMBERS.stream().map(member -> new EntityBuiltins.Member(
                member.name(), member.type(), member.writeType(), member.function(),
                member.signature().replace("NBTRef<T>", referenceType), member.documentation())).toList();
    }

    public static String sourceOwner(String type) {
        if ("nbt".equals(EntityBuiltins.simple(type))) return SOURCE_OWNER;
        if (List.of("Storage", "BlockRef").contains(EntityBuiltins.simple(type))) return HOST_SOURCE_OWNER;
        if (type == null || !type.strip().endsWith(">")) return null;
        int generic = type.indexOf('<');
        return generic >= 0 && "NBTRef".equals(EntityBuiltins.simple(type.substring(0, generic)))
                ? REFERENCE_SOURCE_OWNER : null;
    }

    public static String referenceFactoryType(String expression) {
        String text = expression.strip();
        var factory = REFERENCE_FACTORY.matcher(text);
        if (!factory.find()) return null;
        int open = factory.end();
        if (factory.group(1).equals("scoreRef") || factory.group(1).equals("blockAt")) {
            return text.charAt(open) == '(' && MemberExpressions.endsAtCall(text, open)
                    ? factory.group(1).equals("scoreRef") ? "ScoreRef" : "BlockRef" : null;
        }
        if (text.charAt(open) != '<') return null;
        int depth = 1;
        for (int end = open + 1; end < text.length(); end++) {
            char ch = text.charAt(end);
            if (ch == '<') depth++;
            else if (ch == '>' && text.charAt(end - 1) != '-' && --depth == 0) {
                int call = end + 1;
                while (call < text.length() && Character.isWhitespace(text.charAt(call))) call++;
                if (call == text.length() || text.charAt(call) != '(' || !MemberExpressions.endsAtCall(text, call)) return null;
                return "NBTRef<" + text.substring(open + 1, end).strip() + ">";
            }
        }
        return null;
    }

    public static EntityBuiltins.Member member(String type, String name) {
        return members(type).stream().filter(it -> it.name().equals(name)).findFirst().orElse(null);
    }

    public static String source() {
        return source(SOURCE_OWNER, MEMBERS) + source(REFERENCE_SOURCE_OWNER + "<T>", REFERENCE_MEMBERS) +
                source(HOST_SOURCE_OWNER, List.of(datMember("NBTView<nbt>")));
    }

    private static String source(String owner, List<EntityBuiltins.Member> members) {
        var text = new StringBuilder("\n/// Compiler-owned NBT operations.\ndata " + owner + " {\n");
        for (var member : members)
            text.append("/// ").append(member.documentation()).append('\n').append(member.signature()).append(" {}\n");
        return text.append("}\n").toString();
    }
}
