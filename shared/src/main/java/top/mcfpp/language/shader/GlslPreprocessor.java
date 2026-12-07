package top.mcfpp.language.shader;

import java.util.*;
import java.util.regex.Pattern;

final class GlslPreprocessor {
    private static final Pattern DIRECTIVE = Pattern.compile("#[ \t]*(\\w+)[ \t]*([\\s\\S]*)");
    private static final Pattern ARGUMENT = Pattern.compile("\\s*([<\"])([^>\"]+)([>\"])");
    private static final Pattern NAME = Pattern.compile("\\s*([A-Za-z_]\\w*)");
    private static final Pattern WHOLE_WORD = Pattern.compile("[A-Za-z_]\\w*");
    private static final Pattern UNSIGNED_SUFFIX = Pattern.compile("[uU]$");
    private static final Pattern COMMENT = Pattern.compile("//[^\\r\\n]*|/\\*[\\s\\S]*?\\*/|\\\\\\r?\\n");
    private static final Set<String> FLAGS = Set.of("version", "extension", "define", "undef", "if", "ifdef", "ifndef",
            "elif", "else", "endif", "line", "error", "pragma", "include", "moj_import");
    private static final Map<String, Integer> PRECEDENCE = Map.ofEntries(
            Map.entry("||", 1), Map.entry("^^", 2), Map.entry("&&", 3), Map.entry("|", 4), Map.entry("^", 5), Map.entry("&", 6),
            Map.entry("==", 7), Map.entry("!=", 7), Map.entry("<", 8), Map.entry("<=", 8), Map.entry(">", 8), Map.entry(">=", 8),
            Map.entry("<<", 9), Map.entry(">>", 9), Map.entry("+", 10), Map.entry("-", 10),
            Map.entry("*", 11), Map.entry("/", 11), Map.entry("%", 11));
    record Import(String path, boolean quoted, int start, int end) {}
    record Frame(boolean parent, boolean matched, boolean otherwise, GlslLexer.Token start) {}
    record Directive(String name, String argument, int argumentOffset) {}
    record Result(List<GlslLexer.Token> tokens, List<GlslParser.Problem> problems, int version,
                  Set<String> extensions, Set<Integer> activeBranches, Set<Integer> macroUses) {}
    interface ImportHandler { void accept(Import item); }

    private GlslPreprocessor() {}

    static Set<String> directives() { return FLAGS; }

    static Directive directive(GlslLexer.Token token) {
        if (token.kind() != GlslLexer.Kind.DIRECTIVE) return null;
        var match = DIRECTIVE.matcher(token.text());
        if (!match.matches()) return null;
        String argument = COMMENT.matcher(match.group(2)).replaceAll(result -> " ".repeat(result.group().length()));
        return new Directive(match.group(1), argument, token.start() + match.start(2));
    }

    static String condition(Directive directive) {
        return switch (directive.name) {
            case "if", "elif" -> directive.argument;
            case "ifdef" -> "defined(" + directive.argument.strip() + ")";
            case "ifndef" -> "!defined(" + directive.argument.strip() + ")";
            default -> "";
        };
    }

    static Result process(List<GlslLexer.Token> tokens, ShaderWorkspace.View view, Map<String, String> macros,
                          int inheritedVersion, Map<Integer, Integer> selections, ImportHandler handler) {
        var activeTokens = new ArrayList<GlslLexer.Token>();
        var problems = new ArrayList<GlslParser.Problem>();
        var extensions = new LinkedHashSet<String>();
        var branches = new HashSet<Integer>();
        var macroUses = new HashSet<Integer>();
        var stack = new ArrayDeque<Frame>();
        int version = inheritedVersion;
        boolean active = true;
        for (var token : tokens) {
            if (token.kind() != GlslLexer.Kind.DIRECTIVE) {
                if (active) {
                    var expanded = expandWord(token, macros);
                    if (expanded.kind() == GlslLexer.Kind.WORD && macros.containsKey(expanded.text())) {
                        macroUses.add(token.start());
                    }
                    activeTokens.add(expanded);
                }
                continue;
            }
            var directive = directive(token);
            if (directive == null) continue;
            String name = directive.name;
            String argument = directive.argument;
            if (name.equals("if") || name.equals("ifdef") || name.equals("ifndef")) {
                Integer forced = selections.get(token.start());
                boolean selected = forced == null ? evaluate(condition(directive), macros) : forced == token.start();
                stack.push(new Frame(active, selected, false, token));
                active = active && selected;
                if (active) branches.add(token.start());
            } else if (name.equals("else") || name.equals("elif")) {
                if (stack.isEmpty() || stack.peek().otherwise) {
                    problem(problems, token, "Unexpected #" + name);
                    continue;
                }
                var frame = stack.pop();
                Integer forced = selections.get(frame.start.start());
                boolean selected = forced == null ? name.equals("else") || evaluate(argument, macros) : forced == token.start();
                active = frame.parent && !frame.matched && selected;
                stack.push(new Frame(frame.parent, frame.matched || selected, name.equals("else"), frame.start));
                if (active) branches.add(token.start());
            } else if (name.equals("endif")) {
                if (stack.isEmpty()) problem(problems, token, "Unexpected #endif");
                else active = stack.pop().parent;
            } else if (active) {
                switch (name) {
                    case "version" -> {
                        try {
                            version = Integer.parseInt(argument.strip().split("\\s+", 2)[0]);
                            macros.put("__VERSION__", Integer.toString(version));
                        } catch (NumberFormatException invalid) {
                            problem(problems, token, "Expected a GLSL version number");
                        }
                    }
                    case "extension" -> {
                        int colon = argument.indexOf(':');
                        if (colon < 0) problem(problems, token, "Expected '#extension name : behavior'");
                        else if (argument.substring(colon + 1).strip().equals("disable")) extensions.remove(argument.substring(0, colon).strip());
                        else extensions.add(argument.substring(0, colon).strip());
                    }
                    case "define" -> {
                        var match = NAME.matcher(argument);
                        if (match.lookingAt()) macros.put(match.group(1), argument.substring(match.end()).strip());
                        else problem(problems, token, "Expected a macro name");
                    }
                    case "undef" -> macros.remove(argument.strip());
                    case "error" -> problem(problems, token, argument.strip());
                    case "include", "moj_import" -> {
                        if (!view.version().isEmpty() && !name.equals(view.directive())) {
                            problem(problems, token, "Minecraft " + view.version() + " uses #" + view.directive());
                        } else {
                            var match = ARGUMENT.matcher(argument);
                            if (!match.matches() || !(match.group(1).equals("<") ? match.group(3).equals(">") : match.group(3).equals("\""))) {
                                // Trailing comments are sanitized to spaces above.
                                match = ARGUMENT.matcher(argument.stripTrailing());
                            }
                            if (match.matches() && (match.group(1).equals("<") ? match.group(3).equals(">") : match.group(3).equals("\""))) {
                                int offset = directive.argumentOffset;
                                handler.accept(new Import(match.group(2), match.group(1).equals("\""), offset + match.start(2), offset + match.end(2)));
                            } else problem(problems, token, "Expected a quoted or angle bracket shader path");
                        }
                    }
                    default -> {
                        if (!FLAGS.contains(name)) problem(problems, token, "Unknown GLSL directive #" + name);
                    }
                }
            }
        }
        for (var frame : stack) problem(problems, frame.start, "Missing #endif");
        return new Result(activeTokens, problems, version, Set.copyOf(extensions), Set.copyOf(branches), Set.copyOf(macroUses));
    }

    private static GlslLexer.Token expandWord(GlslLexer.Token token, Map<String, String> macros) {
        if (token.kind() != GlslLexer.Kind.WORD) return token;
        String value = token.text();
        for (int i = 0; i < 16; i++) {
            String next = macros.get(value);
            if (next == null || !WHOLE_WORD.matcher(next).matches()) break;
            value = next;
        }
        return value.equals(token.text()) ? token : new GlslLexer.Token(token.kind(), value, token.start(), token.end());
    }

    private static void problem(List<GlslParser.Problem> problems, GlslLexer.Token token, String message) {
        problems.add(new GlslParser.Problem(token.start(), token.end(), message));
    }

    static boolean evaluate(String expression, Map<String, String> macros) {
        return new Expression(expression, macros, 0).parse(1) != 0;
    }

    private static final class Expression {
        private final List<String> tokens;
        private final Map<String, String> macros;
        private final int expansion;
        private int cursor;

        Expression(String text, Map<String, String> macros, int expansion) {
            this.tokens = GlslLexer.lex(text).stream().filter(t -> t.kind() != GlslLexer.Kind.SPACE)
                    .map(GlslLexer.Token::text).limit(512).toList();
            this.macros = macros;
            this.expansion = expansion;
        }

        long parse(int minimum) {
            String word = next();
            long value = switch (word) {
                case "(", "!", "~", "+", "-" -> unary(word);
                case "defined" -> {
                    boolean parenthesized = peek().equals("(");
                    if (parenthesized) next();
                    boolean exists = macros.containsKey(next());
                    if (parenthesized && peek().equals(")")) next();
                    yield exists ? 1 : 0;
                }
                case "true" -> 1;
                default -> number(word);
            };
            while (PRECEDENCE.getOrDefault(peek(), 0) >= minimum) {
                String operator = next();
                value = binary(operator, value, parse(PRECEDENCE.get(operator) + 1));
            }
            return value;
        }

        private long unary(String op) {
            long value = parse(op.equals("(") ? 1 : 12);
            if (op.equals("(") && peek().equals(")")) next();
            return switch (op) {
                case "!" -> value == 0 ? 1 : 0;
                case "~" -> ~value;
                case "-" -> -value;
                default -> value;
            };
        }

        private long number(String word) {
            String replacement = macros.get(word);
            if (replacement != null) {
                if (replacement.isEmpty()) return 1;
                if (expansion < 16 && !replacement.equals(word)) return new Expression(replacement, macros, expansion + 1).parse(1);
                return 0;
            }
            try { return Long.decode(UNSIGNED_SUFFIX.matcher(word).replaceFirst("")); }
            catch (NumberFormatException ignored) { return 0; }
        }

        private String peek() { return cursor < tokens.size() ? tokens.get(cursor) : ""; }
        private String next() { String word = peek(); cursor++; return word; }
        private static long binary(String op, long a, long b) {
            return switch (op) {
                case "||" -> a != 0 || b != 0 ? 1 : 0;
                case "&&" -> a != 0 && b != 0 ? 1 : 0;
                case "^^" -> (a != 0) != (b != 0) ? 1 : 0;
                case "|" -> a | b;
                case "^" -> a ^ b;
                case "&" -> a & b;
                case "==" -> a == b ? 1 : 0;
                case "!=" -> a != b ? 1 : 0;
                case "<" -> a < b ? 1 : 0;
                case "<=" -> a <= b ? 1 : 0;
                case ">" -> a > b ? 1 : 0;
                case ">=" -> a >= b ? 1 : 0;
                case "<<" -> a << b;
                case ">>" -> a >> b;
                case "+" -> a + b;
                case "-" -> a - b;
                case "*" -> a * b;
                case "/" -> b == 0 ? 0 : a / b;
                case "%" -> b == 0 ? 0 : a % b;
                default -> 0;
            };
        }
    }
}
