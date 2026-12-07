package top.mcfpp.language;

import top.mcfpp.syntax.IdentifierSyntax;

import java.util.regex.Pattern;

/** Recognizes the parent slot while a template header is still incomplete. */
public record TemplateParentSite(String child, boolean entity, String qualifier, String prefix, int start) {
    private static final String NAME = "(?:[\\p{L}_][\\p{L}\\p{Nd}_]*|`[^`\\r\\n]+`)";
    private static final Pattern HEADER = Pattern.compile("(?<![\\p{L}\\p{Nd}_$.])(?:object\\s+)?(data|entity)\\s+(" + NAME + ")");
    private static final Pattern PARENT = Pattern.compile("(?:(" + NAME + "(?:\\." + NAME + ")*)\\s*:\\s*)?"
            + "([\\p{L}\\p{Nd}_]*|`[^`\\r\\n]*`?)");

    public static TemplateParentSite at(CharSequence source, int offset) {
        if (offset < 0 || offset > source.length()) return null;
        var header = HEADER.matcher(source).region(0, offset);
        if (!header.find()) return null;
        var code = McfppCodeMask.scan(source, offset);
        TemplateParentSite site = null;
        do {
            if (code.includes(header.start())) {
                site = parentSlot(source, offset, code, header.end(),
                        IdentifierSyntax.canonicalName(header.group(2)), header.group(1).equals("entity"));
            }
        } while (header.find());
        return site;
    }

    private static TemplateParentSite parentSlot(CharSequence source, int offset, McfppCodeMask code,
                                                  int start, String child, boolean entity) {
        int colon = skipWhitespace(source, start, offset);
        if (colon < offset && source.charAt(colon) == '<') {
            int depth = 1;
            while (++colon < offset && depth != 0) {
                if (!code.includes(colon)) continue;
                if (source.charAt(colon) == '<') depth++;
                if (source.charAt(colon) == '>' && source.charAt(colon - 1) != '-') depth--;
            }
            colon = skipWhitespace(source, colon, offset);
        }
        if (colon >= offset || source.charAt(colon) != ':' || !code.includes(colon)) return null;
        int segment = colon + 1;
        int angles = 0;
        for (int i = segment; i < offset; i++) {
            if (!code.includes(i)) continue;
            char c = source.charAt(i);
            if (c == '<') angles++;
            else if (c == '>' && source.charAt(i - 1) != '-') angles--;
            else if (angles == 0 && (c == '{' || c == '}' || c == ';' || c == '=')) return null;
            else if (angles == 0 && c == ',') segment = i + 1;
        }
        int content = skipWhitespace(source, segment, offset);
        var parent = PARENT.matcher(source).region(content, offset);
        if (angles != 0 || !parent.matches()) return null;
        String raw = parent.group(2);
        String prefix = raw.startsWith("`") ? raw.substring(1, raw.endsWith("`") && raw.length() > 1 ? raw.length() - 1 : raw.length()) : raw;
        return new TemplateParentSite(child, entity, parent.group(1), prefix, parent.start(2));
    }

    private static int skipWhitespace(CharSequence source, int start, int end) {
        while (start < end && Character.isWhitespace(source.charAt(start))) start++;
        return start;
    }
}
