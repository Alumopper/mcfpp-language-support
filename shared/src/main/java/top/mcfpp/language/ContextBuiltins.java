package top.mcfpp.language;

import java.util.*;

/** Nominal, scoped context interfaces shared by both editor front ends. */
public final class ContextBuiltins {
    private ContextBuiltins() {}
    public static final List<String> TYPES = List.of("Context", "DimensionContext", "PosContext", "RotationContext",
        "AnchorContext", "EntityContext", "ExecutionContext", "EntityExecutionContext", "RelationContext",
        "ContextPosition", "ContextRotation", "ContextDimension", "ContextAnchor");
    private static final Map<String, List<String>> PARENTS = Map.of(
        "DimensionContext", List.of("Context"), "PosContext", List.of("DimensionContext"),
        "RotationContext", List.of("Context"), "AnchorContext", List.of("Context"), "EntityContext", List.of("Context"),
        "ExecutionContext", List.of("PosContext", "RotationContext", "AnchorContext"),
        "EntityExecutionContext", List.of("ExecutionContext", "EntityContext"), "RelationContext", List.of("EntityExecutionContext"));
    public static final List<String> RELATIONS = List.of("onPassengers", "onVehicle", "onOrigin", "onOwner",
        "onController", "onLeasher", "onTarget", "onAttacker");
    public static final String FIRST_PASSENGER = "tryFirstPassenger";
    public static final List<String> ENTRIES = List.of("withCurrentCtx", "withPosCtx", "withEntityCtx", "withPositionedCtx",
        "withRotationCtx", "withFacingCtx", "withDimensionCtx", "withAlignedCtx", "withAnchorCtx", "withHeightmapCtx",
        "withSummonedCtx", "forEach", "forEachAt");
    private static final Map<String, List<EntityBuiltins.Member>> MEMBERS = new LinkedHashMap<>();
    static {
        MEMBERS.put("DimensionContext", List.of(field("dimension", "ContextDimension")));
        MEMBERS.put("PosContext", List.of(field("pos", "ContextPosition"), field("block", "BlockRef")));
        MEMBERS.put("RotationContext", List.of(field("rotation", "ContextRotation")));
        MEMBERS.put("AnchorContext", List.of(field("anchor", "ContextAnchor")));
        List<EntityBuiltins.Member> relations = new ArrayList<>();
        for (String name : RELATIONS) relations.add(entry(name, "", "RelationContext"));
        relations.add(method(FIRST_PASSENGER, "bool", "predicate: (RelationContext) -> bool, action: (RelationContext) -> void",
            "Checks direct passengers in order. Runs the action for the first match and returns whether a passenger matched."));
        List<EntityBuiltins.Member> entity = new ArrayList<>(relations);
        entity.addFirst(field("executor", "entity"));
        MEMBERS.put("EntityContext", List.copyOf(entity));
        List<EntityBuiltins.Member> execution = new ArrayList<>();
        execution.add(method("local", "ContextPosition", "x: double, y: double, z: double", "A position bound to this context's executor, rotation and anchor."));
        execution.addAll(relations);
        MEMBERS.put("ExecutionContext", List.copyOf(execution));
        MEMBERS.put("ContextPosition", List.of(field("block", "BlockRef"),
            method("offset", "ContextPosition", "x: double, y: double, z: double",
                "Adds a world-coordinate offset while retaining this position's source identity and dimension.")));
    }
    private static EntityBuiltins.Member field(String name, String type) {
        return new EntityBuiltins.Member(name, type, null, false, name + ": " + type,
            "Read-only borrowed context component. Its identity is preserved before a conflicting context switch; it cannot escape the synchronous scope.");
    }
    private static EntityBuiltins.Member method(String name, String result, String parameters, String doc) {
        return new EntityBuiltins.Member(name, result, null, true, "func " + name + "(" + parameters + "): " + result, doc);
    }
    private static EntityBuiltins.Member entry(String name, String operands, String callback) {
        return method(name, "void", (operands.isEmpty() ? "" : operands + ", ") + "callback: (" + callback + ") -> void",
            "Enters a synchronous execution context. The callback parameter provides lexical context dependencies; the caller's context resumes after the callback.");
    }
    public static List<EntityBuiltins.Member> entityMembers() {
        return List.of(entry("withEntityCtx", "", "EntityExecutionContext"), entry("withPosCtx", "", "ExecutionContext"),
            entry("withPositionedCtx", "", "ExecutionContext"), entry("withRotationCtx", "", "ExecutionContext"),
            entry("withFacingCtx", "anchor: Anchor", "ExecutionContext"),
            entry("forEach", "", "EntityExecutionContext"), entry("forEachAt", "", "EntityExecutionContext"));
    }
    public static List<EntityBuiltins.Member> globals() {
        return List.of(entry("withCurrentCtx", "", "ExecutionContext"), entry("withPosCtx", "position: pos3", "ExecutionContext"),
            entry("withPosCtx", "position: ContextPosition", "ExecutionContext"), entry("withRotationCtx", "rotation: Rotation", "ExecutionContext"),
            entry("withRotationCtx", "rotation: ContextRotation", "ExecutionContext"), entry("withFacingCtx", "position: pos3", "ExecutionContext"),
            entry("withDimensionCtx", "dimension: Dimension", "ExecutionContext"), entry("withDimensionCtx", "dimension: ContextDimension", "ExecutionContext"),
            entry("withAlignedCtx", "axes: Axes", "ExecutionContext"), entry("withAnchorCtx", "anchor: Anchor", "ExecutionContext"),
            entry("withAnchorCtx", "anchor: ContextAnchor", "ExecutionContext"), entry("withHeightmapCtx", "heightmap: Heightmap", "ExecutionContext"),
            entry("withSummonedCtx", "entityType: EntityType", "EntityExecutionContext"));
    }
    public static boolean isType(String type) { return TYPES.contains(EntityBuiltins.simple(type)); }
    public static boolean isEntry(String name) { return ENTRIES.contains(name) || isRelation(name); }
    private static boolean isRelation(String name) { return RELATIONS.contains(name) || FIRST_PASSENGER.equals(name); }
    public static List<String> parents(String type) { return PARENTS.getOrDefault(EntityBuiltins.simple(type), List.of()); }
    public static List<String> owners(String type) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        ArrayDeque<String> pending = new ArrayDeque<>();
        pending.add(EntityBuiltins.simple(type));
        while (!pending.isEmpty()) { String current = pending.removeFirst(); if (result.add(current)) pending.addAll(parents(current)); }
        return List.copyOf(result);
    }
    public static boolean isSubtype(String actual, String expected) { return owners(actual).contains(EntityBuiltins.simple(expected)); }
    public static List<EntityBuiltins.Member> members(String type) {
        LinkedHashMap<String, EntityBuiltins.Member> result = new LinkedHashMap<>();
        for (String owner : owners(type)) for (var member : MEMBERS.getOrDefault(owner, List.of())) result.putIfAbsent(member.name(), member);
        return List.copyOf(result.values());
    }
    public static Map<String, List<EntityBuiltins.Member>> declaredMembers() { return Collections.unmodifiableMap(MEMBERS); }
    public static String callbackType(String name, String ambient) {
        if (isRelation(name)) return "RelationContext";
        if (name.equals("forEach") || name.equals("forEachAt")) return "EntityExecutionContext";
        if (name.equals("withEntityCtx") || name.equals("withSummonedCtx")) return "EntityExecutionContext";
        if (isSubtype(ambient, "RelationContext")) return "RelationContext";
        return isSubtype(ambient, "EntityContext") ? "EntityExecutionContext" : "ExecutionContext";
    }
    public record Callback(String entry, String resultType) {}

    public static String entryBefore(String source, int offset) {
        Callback callback = callbackBefore(source, offset);
        return callback == null ? null : callback.entry();
    }

    /** Locate a callback at the start of an argument or immediately after the call. */
    public static Callback callbackBefore(String source, int offset) {
        int end = Math.min(offset, source.length());
        McfppCodeMask code = McfppCodeMask.scan(source, end);
        int last = previousCode(source, code, end - 1);
        if (last < code.start()) return null;
        char previous = source.charAt(last);
        int nameEnd = last;
        if (previous == '(' || previous == ',' || previous == ')') {
            int open = previous == '(' ? last : openingParenthesis(source, code, last);
            if (open < 0) return null;
            nameEnd = previousCode(source, code, open - 1);
        }
        int start = nameEnd + 1;
        while (start > code.start() && code.includes(start - 1) && Character.isUnicodeIdentifierPart(source.charAt(start - 1))) start--;
        String entry = source.substring(start, nameEnd + 1);
        if (!isEntry(entry)) return null;
        return new Callback(entry, FIRST_PASSENGER.equals(entry) && previous == '(' ? "bool" : "void");
    }

    private static int previousCode(String source, McfppCodeMask code, int offset) {
        while (offset >= code.start() && (!code.includes(offset) || Character.isWhitespace(source.charAt(offset)))) offset--;
        return offset;
    }

    private static int openingParenthesis(String source, McfppCodeMask code, int end) {
        int parentheses = 0, braces = 0, brackets = 0;
        for (int i = end - 1; i >= code.start(); i--) {
            if (!code.includes(i)) continue;
            switch (source.charAt(i)) {
                case '}' -> braces++;
                case '{' -> { if (braces-- == 0) return -1; }
                case ']' -> brackets++;
                case '[' -> { if (brackets-- == 0) return -1; }
                case ')' -> { if (braces == 0 && brackets == 0) parentheses++; }
                case '(' -> { if (braces == 0 && brackets == 0 && parentheses-- == 0) return i; }
                case ';' -> { if (braces == 0 && brackets == 0 && parentheses == 0) return -1; }
            }
        }
        return -1;
    }
    public static String source() {
        StringBuilder text = new StringBuilder();
        for (String type : TYPES) {
            text.append("/// Scoped compiler context; nominal inheritance, synchronous lifetime.\ndata ").append(type);
            if (!parents(type).isEmpty()) text.append(": ").append(String.join(", ", parents(type)));
            text.append(" {\n");
            for (var member : MEMBERS.getOrDefault(type, List.of())) {
                text.append("    /// ").append(member.documentation()).append('\n').append("    ");
                text.append(member.function() ? member.signature() + " {}" : "var " + member.name() + ": " + member.type() + ";").append('\n');
            }
            text.append("}\n");
        }
        for (var entry : globals()) text.append("/// ").append(entry.documentation()).append('\n').append(entry.signature()).append(" {}\n");
        return text.toString();
    }
}
