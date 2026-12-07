package top.mcfpp.intellij.lang;

import top.mcfpp.syntax.IdentifierSyntax;

final class McfppNames {
    private McfppNames() {
    }

    static boolean isIdentifier(String value) {
        if (value == null || value.isEmpty()) return false;
        if (value.startsWith("`")) return value.endsWith("`") && isRepresentable(canonical(value));
        int first = value.codePointAt(0);
        if (!(Character.isUnicodeIdentifierStart(first) || first == '_' || first == '$')) return false;
        for (int offset = Character.charCount(first); offset < value.length(); ) {
            int codePoint = value.codePointAt(offset);
            if (!(Character.isUnicodeIdentifierPart(codePoint) || codePoint == '_' || codePoint == '$')) return false;
            offset += Character.charCount(codePoint);
        }
        return true;
    }

    static boolean isRepresentable(String canonicalName) {
        return canonicalName != null && IdentifierSyntax.isRepresentable(canonicalName);
    }

    static String canonical(String spelling) {
        return IdentifierSyntax.canonicalName(spelling);
    }

    static String spelling(String name) {
        return IdentifierSyntax.sourceSpelling(name);
    }

    static String escapedPrefix(String source, int offset) {
        int line = Math.max(source.lastIndexOf('\n', offset - 1), source.lastIndexOf('\r', offset - 1)) + 1;
        int tick = source.lastIndexOf('`', offset - 1);
        if (tick < line) return null;
        var tokens = McfppTokenScanner.lex(source.substring(line, offset)).tokens();
        if (tokens.isEmpty()) return null;
        var token = tokens.getLast();
        return token.type() == McfppTokenTypes.BAD_CHARACTER && token.text().startsWith("`")
                && token.end() == offset - line ? token.text() : null;
    }
}
