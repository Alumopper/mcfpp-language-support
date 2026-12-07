package top.mcfpp.language.shader;

import java.util.*;
import java.util.regex.Pattern;

/** Offsets are UTF-16 indices shared by PSI and LSP. */
public final class GlslLexer {
    public enum Kind { WORD, NUMBER, OPERATOR, COMMENT, DIRECTIVE, STRING, SPACE, INVALID }
    public record Token(Kind kind, String text, int start, int end) {}

    private static final Pattern LEXEME = Pattern.compile(
            "(?<space>\\s+)|(?<comment>//[^\\r\\n]*)"
            + "|(?<directive>\\#(?:\\\\\\r?\\n|[^\\r\\n])*)|(?<string>\"[^\"\\r\\n]*\"?)"
            + "|(?<number>0[xX][0-9a-fA-F]+[uU]?|(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?(?:lf|LF|[fFuU])?)"
            + "|(?<word>[a-zA-Z_][a-zA-Z_0-9]*)|(?<operator><<=|>>=|<<|>>|\\+\\+|--|&&|\\|\\||\\^\\^|[+*/%&|^!=<>-]=|[{}()\\[\\];,.?:~!+*/%&|^=<>-])|(?<invalid>.)");

    private GlslLexer() {}

    private static final Kind[] KINDS = Kind.values();
    private static final String[] GROUPS = Arrays.stream(KINDS).map(kind -> kind.name().toLowerCase(Locale.ROOT)).toArray(String[]::new);

    public static List<Token> lex(CharSequence text) {
        var tokens = new ArrayList<Token>();
        var matcher = LEXEME.matcher(text);
        int offset = 0;
        while (offset < text.length()) {
            if (offset + 1 < text.length() && text.charAt(offset) == '/' && text.charAt(offset + 1) == '*') {
                int end = offset + 2;
                while (end + 1 < text.length() && !(text.charAt(end) == '*' && text.charAt(end + 1) == '/')) end++;
                end = Math.min(text.length(), end + 2);
                tokens.add(new Token(Kind.COMMENT, text.subSequence(offset, end).toString(), offset, end));
                offset = end;
                continue;
            }
            if (!matcher.find(offset)) break;
            for (int i = 0; i < KINDS.length; i++) {
                if (matcher.start(GROUPS[i]) != -1) {
                    tokens.add(new Token(KINDS[i], matcher.group(), matcher.start(), matcher.end()));
                    break;
                }
            }
            offset = matcher.end();
        }
        return tokens;
    }
}
