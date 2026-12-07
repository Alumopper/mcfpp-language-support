package top.mcfpp.language;

import org.antlr.v4.runtime.CharStreams;
import top.mcfpp.antlr.mcfppLexer;
import top.mcfpp.language.AnnotationCatalog.Target;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Set;

/** Caret contexts that remain available while the compiler parser is recovering an incomplete edit. */
public final class AnnotationEditorSites {
    public record NameSite(int start, int end, boolean hasArguments, Set<Target> targets) {}
    public record Arguments(String name, int open, int argumentStart, int index, Set<Target> targets) {}
    public record KindSite(int start, int end, boolean quoted) {}

    private AnnotationEditorSites() {}

    public static NameSite nameAt(String source, int caret) {
        int start = caret;
        while (start > 0 && Character.isUnicodeIdentifierPart(source.charAt(start - 1))) start--;
        if (start == 0 || source.charAt(start - 1) != '@') return null;
        int end = caret;
        while (end < source.length() && Character.isUnicodeIdentifierPart(source.charAt(end))) end++;
        var targets = targetsAt(source, start - 1);
        if (targets.isEmpty()) return null;
        int after = skipSpace(source, end);
        if (after < source.length() && source.charAt(after) == ':') end = caret;
        return new NameSite(start - 1, end, after < source.length() && source.charAt(after) == '(', targets);
    }

    public static Arguments argumentsAt(String source, int caret) {
        int at = source.lastIndexOf('@', caret - 1);
        if (at < 0) return null;
        var mask = McfppCodeMask.scan(source, caret);
        if (mask.start() != 0) return null;
        while (at >= 0 && !mask.includes(at)) at = source.lastIndexOf('@', at - 1);
        if (at < 0) return null;
        int end = at + 1;
        while (end < caret && Character.isUnicodeIdentifierPart(source.charAt(end))) end++;
        if (end == at + 1) return null;
        int open = skipSpace(source, end);
        if (open >= caret || source.charAt(open) != '(') return null;
        int index = 0;
        int argumentStart = open + 1;
        var closes = new ArrayDeque<Character>();
        for (int i = open + 1; i < caret; i++) {
            if (!mask.includes(i)) continue;
            switch (source.charAt(i)) {
                case '(' -> closes.push(')');
                case '[' -> closes.push(']');
                case '{' -> closes.push('}');
                case ')', ']', '}' -> {
                    if (closes.isEmpty() || closes.pop() != source.charAt(i)) return null;
                }
                case ',' -> {
                    if (closes.isEmpty()) {
                        index++;
                        argumentStart = i + 1;
                    }
                }
                default -> { }
            }
        }
        var targets = targetsAt(source, at);
        return targets.isEmpty() ? null : new Arguments(source.substring(at + 1, end), open, argumentStart, index, targets);
    }

    public static KindSite kindAt(String source, int caret, Arguments arguments) {
        int start = skipSpace(source, arguments.argumentStart());
        if (start >= caret) {
            if (start < source.length() && (source.charAt(start) == '"' || source.charAt(start) == '\'')) return null;
            return new KindSite(caret, caret, false);
        }
        char quote = source.charAt(start++);
        if (quote != '"' && quote != '\'') return null;
        for (int i = start; i < caret; i++) if (!kindCharacter(source.charAt(i))) return null;
        int end = caret;
        while (end < source.length() && kindCharacter(source.charAt(end))) end++;
        return new KindSite(start, end, true);
    }

    private static Set<Target> targetsAt(String source, int annotation) {
        var mask = McfppCodeMask.scan(source, annotation + 1);
        if (mask.start() != 0 || !mask.includes(annotation)) return Set.of();
        var lexer = new mcfppLexer(CharStreams.fromString(source.substring(0, annotation)));
        lexer.removeErrorListeners();
        var tokens = lexer.getAllTokens().stream().filter(token -> token.getType() != mcfppLexer.NL &&
                token.getChannel() == org.antlr.v4.runtime.Token.DEFAULT_CHANNEL && token.getType() != mcfppLexer.DOC_COMMENT)
                .map(token -> token.getText()).toList();
        if (tokens.isEmpty()) return Set.of(Target.NAMED_DATA, Target.TEST_FUNCTION);
        if (parameterStart(tokens)) return Set.of(Target.PARAMETER);
        int line = Math.max(source.lastIndexOf('\n', annotation - 1), source.lastIndexOf('\r', annotation - 1)) + 1;
        String previous = tokens.getLast();
        if (!source.substring(line, annotation).isBlank() && !Set.of("{", "}", ";").contains(previous)) return Set.of();
        var expected = new ArrayDeque<String>();
        for (int i = tokens.size() - 1; i >= 0; i--) {
            var token = tokens.get(i);
            if (balance(token, expected)) continue;
            if (token.equals("{") && expected.isEmpty()) {
                return dataBody(tokens, i) ? Set.of(Target.FIELD, Target.FUNCTION, Target.NAMED_DATA) : Set.of();
            }
            if (expected.isEmpty() && Set.of("(", "[", "<").contains(token)) return Set.of();
        }
        return Set.of(Target.NAMED_DATA, Target.TEST_FUNCTION);
    }

    private static boolean dataBody(List<String> tokens, int open) {
        var expected = new ArrayDeque<String>();
        for (int i = open - 1; i >= 0; i--) {
            String token = tokens.get(i);
            if (balance(token, expected) || !expected.isEmpty()) continue;
            if (token.equals("data") || token.equals("entity")) return true;
            if (Set.of("func", "new", "constructor", "operator", "enum", "{", "}", ";", "=").contains(token)) return false;
        }
        return false;
    }

    private static boolean parameterStart(List<String> tokens) {
        int last = tokens.size() - 1;
        if (tokens.get(last).equals("(")) return declarationHead(tokens, last);
        if (!tokens.get(last).equals(",")) return false;
        var expected = new ArrayDeque<String>();
        for (int i = last - 1; i >= 0; i--) {
            String token = tokens.get(i);
            if (balance(token, expected)) continue;
            if (expected.isEmpty() && token.equals("(")) return declarationHead(tokens, i);
            if (token.equals("(") || token.equals("{") || token.equals("[") || token.equals("<") || token.equals(";")) return false;
        }
        return false;
    }

    private static boolean declarationHead(List<String> tokens, int open) {
        if (open <= 0) return false;
        String name = tokens.get(open - 1);
        if (name.equals("constructor") || name.equals("new")) return open < 2 || !tokens.get(open - 2).equals(".");
        if (open >= 2 && tokens.get(open - 2).equals("operator")) return true;
        var expected = new ArrayDeque<String>();
        for (int i = open - 1; i >= 0; i--) {
            String token = tokens.get(i);
            if (balance(token, expected)) continue;
            if (!expected.isEmpty()) continue;
            if (token.equals("func")) return i < open - 1;
            if (!Character.isUnicodeIdentifierStart(token.codePointAt(0)) && !token.equals(".") && !token.equals(":")) break;
        }
        return false;
    }

    private static boolean balance(String token, ArrayDeque<String> expected) {
        String opener = switch (token) {
            case ")" -> "(";
            case "]" -> "[";
            case "}" -> "{";
            case ">" -> "<";
            default -> null;
        };
        if (opener != null) {
            expected.push(opener);
            return true;
        }
        if (!token.equals(expected.peek())) return false;
        expected.pop();
        return true;
    }

    private static int skipSpace(String source, int start) {
        while (start < source.length() && Character.isWhitespace(source.charAt(start))) start++;
        return start;
    }

    private static boolean kindCharacter(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '/';
    }
}
