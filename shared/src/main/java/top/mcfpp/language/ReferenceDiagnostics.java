package top.mcfpp.language;

import java.util.Set;

/** LSP codes for names that could not be resolved. */
public final class ReferenceDiagnostics {
    public static final String UNDEFINED_SYMBOL = "mcfpp.undefined-symbol";
    public static final String UNKNOWN_MEMBER = "mcfpp.unknown-member";
    public static final String UNKNOWN_ANNOTATION = "mcfpp.unknown-annotation";
    public static final String UNKNOWN_ARGUMENT = "mcfpp.unknown-argument";

    private static final Set<String> CODES = Set.of(UNDEFINED_SYMBOL, UNKNOWN_MEMBER, UNKNOWN_ANNOTATION, UNKNOWN_ARGUMENT);

    private ReferenceDiagnostics() {}

    public static boolean isUnresolved(String code) {
        return code != null && CODES.contains(code);
    }
}
