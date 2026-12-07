package top.mcfpp.language;

import java.util.Set;
import java.util.regex.Pattern;

/** Context checks shared by the native IDEA and language-server completion providers. */
public final class CompletionScope {
    public static final Set<String> VALUE_KEYWORDS = Set.of("this", "super", "true", "false", "null");
    private static final Pattern GENERIC_NAME = Pattern.compile("(?:[\\p{L}_][\\p{L}\\p{Nd}_]*|`[^`\\n]+`)\\s*$");
    private static final Set<String> TYPE_ARGUMENT_OWNERS = Set.of("entityByUUID", "checkType", "summon", "list",
            "map", "dict", "NBTRef", "NBTView", "EntityRef", "entity", "selector");
    private static final Pattern TYPE_START = Pattern.compile("(?:\\b(?:as|typealias)\\s+|:\\s*|[&|]\\s*)"
            + "(?:[\\p{L}\\p{Nd}_:.`]+\\s*)?$");
    private static final Pattern CAST_TYPE = Pattern.compile("\\bas\\s+$");
    private static final Pattern VALUE = Pattern.compile("(?:\\breturn|[=,(\\[+*/%!&|?^-])\\s*$");

    private CompletionScope() {}

    /** The input ends immediately before the identifier being completed. */
    public static boolean isTypeArgumentOrCast(String before) {
        if (CAST_TYPE.matcher(before).find()) return true;
        if (before.lastIndexOf('<') < 0) return false;
        var mask = McfppCodeMask.scan(before, before.length());
        var owner = GENERIC_NAME.matcher(before);
        var context = TYPE_START.matcher(before);
        int closed = 0;
        for (int index = before.length() - 1; index >= mask.start(); index--) {
            if (!mask.includes(index)) continue;
            char token = before.charAt(index);
            if (token == '>' && (index == 0 || before.charAt(index - 1) != '-')) closed++;
            if (token == '<') {
                if (closed > 0) {
                    closed--;
                } else if (owner.region(mask.start(), index).find()) {
                    if (TYPE_ARGUMENT_OWNERS.contains(owner.group().stripTrailing()) ||
                            context.region(mask.start(), owner.start()).find()) return true;
                }
            }
            if (token == ';' || token == '{' || token == '}') break;
        }
        return false;
    }

    public static boolean isValuePosition(String before) {
        return VALUE.matcher(before).find();
    }
}
