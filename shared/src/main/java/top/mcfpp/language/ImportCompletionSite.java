package top.mcfpp.language;

import java.util.regex.Pattern;
import top.mcfpp.syntax.IdentifierSyntax;

/** The editable namespace or symbol at the head of an import statement. */
public record ImportCompletionSite(int start, String prefix, String namespace) {
    private static final String WORD = "(?:`[^`\\r\\n]+`|[\\p{L}_][\\p{L}\\p{Nd}_]*)";
    private static final String PATH = WORD + "(?:[ \\t]*\\.[ \\t]*" + WORD + ")*";
    private static final String PARTIAL = "(?:`[^`\\r\\n]*`?|[\\p{L}_][\\p{L}\\p{Nd}_]*|\\*)?";
    private static final Pattern PREFIX = Pattern.compile("(?:^|[;\\n])[ \\t]*(import)[ \\t]+(?:"
            + "(" + PATH + ")[ \\t]*:[ \\t]*(" + PARTIAL + ")|"
            + "((?:" + WORD + "[ \\t]*\\.[ \\t]*)*" + PARTIAL + "))$");

    public static ImportCompletionSite at(String source, int offset) {
        int line = source.lastIndexOf('\n', offset - 1) + 1;
        var match = PREFIX.matcher(source).region(line, offset);
        if (!match.find() || !McfppCodeMask.scan(source, offset).includes(match.start(1))) return null;
        if (match.group(2) == null) return new ImportCompletionSite(match.start(4), match.group(4), null);
        return new ImportCompletionSite(match.start(3), match.group(3), canonicalPath(match.group(2)));
    }

    public boolean matches(String spelling) {
        return spelling.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    public static String sourcePath(String namespace) {
        return java.util.Arrays.stream(namespace.split("\\.")).map(segment -> segment.equals("entity") ? segment
                : IdentifierSyntax.sourceSpelling(segment)).collect(java.util.stream.Collectors.joining("."));
    }

    private static String canonicalPath(String path) {
        return java.util.Arrays.stream(path.split("[ \\t]*\\.[ \\t]*")).map(IdentifierSyntax::canonicalName)
                .collect(java.util.stream.Collectors.joining("."));
    }
}
