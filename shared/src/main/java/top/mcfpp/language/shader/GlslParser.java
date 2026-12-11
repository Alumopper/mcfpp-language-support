package top.mcfpp.language.shader;

import java.util.*;
import java.util.regex.Pattern;
import static top.mcfpp.language.shader.GlslLexer.Kind.*;
import static top.mcfpp.language.shader.GlslLexer.Token;

/** Recursive descent with statement and declaration recovery for incomplete editor buffers. */
public final class GlslParser {
    public record Problem(int start, int end, String message, boolean unresolvedName) {
        public Problem(int start, int end, String message) { this(start, end, message, false); }
    }
    public record Symbol(String name, String type, String signature, String category, int offset) {}
    public record Port(String direction, String name, String type, Integer location, int start, int end) {}
    private record Scope(int start, int end, List<Symbol> symbols) {}
    public record Result(List<Problem> problems, List<Symbol> exports, Map<String, List<Symbol>> members,
                         List<Port> ports, List<Token> unresolvedVariables, List<Scope> scopes) {
        public List<Symbol> visible(int offset) {
            var visible = new LinkedHashMap<String, Symbol>();
            for (var scope : scopes) {
                if (scope.start > offset || scope.end < offset) continue;
                for (var symbol : scope.symbols) {
                    if (symbol.offset > offset && !symbol.category.equals("function")) continue;
                    visible.put(symbol.category.equals("function") ? symbol.signature : symbol.name, symbol);
                }
            }
            return List.copyOf(visible.values());
        }
    }

    public static final Set<String> SCALAR_TYPES = Set.of("void", "bool", "int", "uint", "float", "double", "atomic_uint");
    public static final Set<String> QUALIFIERS = Set.of("const", "uniform", "in", "out", "inout", "attribute", "varying",
            "flat", "smooth", "noperspective", "centroid", "sample", "invariant", "precise", "highp", "mediump", "lowp",
            "shared", "buffer", "coherent", "volatile", "restrict", "readonly", "writeonly", "patch", "subroutine", "layout");
    public static final Set<String> KEYWORDS = Set.of("struct", "if", "else", "for", "while", "do", "switch", "case",
            "default", "return", "break", "continue", "discard", "true", "false", "precision");
    private static final Pattern TYPE = Pattern.compile(
            "[biud]?vec[234]|d?mat[234](?:x[234])?|[iu]?(?:sampler|image)(?:1D|2D|3D|Cube|2DRect|Buffer)(?:MS)?(?:Array)?(?:Shadow)?");
    private static final Map<String, Integer> BINDING = Map.ofEntries(
            Map.entry(",", 1), Map.entry("=", 2), Map.entry("+=", 2), Map.entry("-=", 2), Map.entry("*=", 2),
            Map.entry("/=", 2), Map.entry("%=", 2), Map.entry("&=", 2), Map.entry("|=", 2), Map.entry("^=", 2),
            Map.entry("<<=", 2), Map.entry(">>=", 2), Map.entry("?", 3), Map.entry("||", 4), Map.entry("^^", 5),
            Map.entry("&&", 6), Map.entry("|", 7), Map.entry("^", 8), Map.entry("&", 9), Map.entry("==", 10),
            Map.entry("!=", 10), Map.entry("<", 11), Map.entry(">", 11), Map.entry("<=", 11), Map.entry(">=", 11),
            Map.entry("<<", 12), Map.entry(">>", 12), Map.entry("+", 13), Map.entry("-", 13),
            Map.entry("*", 14), Map.entry("/", 14), Map.entry("%", 14));
    private static final Set<String> UNARY = Set.of("+", "-", "!", "~", "++", "--");

    private final List<Token> tokens;
    private final List<Problem> problems = new ArrayList<>();
    private final List<Token> unresolvedVariables = new ArrayList<>();
    private final Map<String, List<Symbol>> members = new LinkedHashMap<>();
    private final Set<String> types = new HashSet<>();
    private final List<Port> ports = new ArrayList<>();
    private final List<Scope> scopes = new ArrayList<>();
    private final Deque<List<Symbol>> stack = new ArrayDeque<>();
    private int cursor;
    private int nesting;

    private GlslParser(List<Token> tokens, Collection<Symbol> imported) {
        this.tokens = tokens;
        imported.stream().filter(symbol -> symbol.category.equals("type")).map(Symbol::name).forEach(types::add);
    }

    public static boolean builtInType(String word) { return SCALAR_TYPES.contains(word) || TYPE.matcher(word).matches(); }

    public static Result parse(List<Token> input, Collection<Symbol> imported, int length) {
        var tokens = new ArrayList<Token>();
        for (var token : input) {
            if (token.kind() != SPACE && token.kind() != COMMENT && token.kind() != DIRECTIVE) tokens.add(token);
        }
        tokens.add(new Token(INVALID, "", length, length));
        var parser = new GlslParser(tokens, imported);
        var globals = new ArrayList<Symbol>();
        parser.stack.push(globals);
        while (!parser.eof()) {
            int begin = parser.cursor;
            if (parser.take(";")) continue;
            if (!parser.declaration(true)) {
                parser.error("Expected a GLSL declaration");
                parser.recoverDeclaration();
            }
            if (parser.cursor == begin) parser.next();
        }
        parser.scopes.addFirst(new Scope(0, length, List.copyOf(globals)));
        return new Result(List.copyOf(parser.problems), List.copyOf(globals), Map.copyOf(parser.members),
                List.copyOf(parser.ports), List.copyOf(parser.unresolvedVariables), List.copyOf(parser.scopes));
    }

    private boolean declaration(boolean global) {
        if (!startsDeclaration()) return false;
        String direction = "";
        Integer location = null;
        while (QUALIFIERS.contains(word())) {
            String qualifier = next().text();
            if (qualifier.equals("in") || qualifier.equals("out")) direction = qualifier;
            if ((qualifier.equals("layout") || qualifier.equals("subroutine")) && take("(")) {
                while (!eof() && !at(")") && !at(";") && !at("{")) {
                    if (take("location") && take("=")) {
                        try { location = Integer.decode(word()); } catch (NumberFormatException ignored) {}
                    }
                    next();
                }
                require(")");
            }
        }

        if (take(";")) return true;
        if (take("precision")) {
            if (Set.of("highp", "mediump", "lowp").contains(word())) next();
            identifier("Expected precision type");
            require(";");
            return true;
        }
        if (take("struct")) {
            Token name = token().kind() == WORD ? next() : null;
            if (take("{")) {
                String type = name == null ? "<struct@" + token().start() + ">" : name.text();
                defineBlock(type, name);
                if (!take(";")) declarators(type, direction, location, global, identifier("Expected variable name"));
                return true;
            }
            error("Expected struct body");
            return true;
        }

        Token type = identifier("Expected type or interface block");
        if (type == null) return true;
        if (take("{")) {
            var fields = defineBlock(type.text(), type);
            if (take(";")) stack.peek().addAll(fields);
            else declarators(type.text(), direction, location, global, identifier("Expected interface instance"));
            return true;
        }
        String typeName = arraySuffix(type.text());
        Token name = identifier("Expected declaration name");
        if (name == null) return true;
        if (global && take("(")) function(typeName, name);
        else declarators(typeName, direction, location, global, name);
        return true;
    }

    private List<Symbol> defineBlock(String type, Token name) {
        var fields = new ArrayList<Symbol>();
        stack.push(fields);
        while (!eof() && !at("}")) {
            int begin = cursor;
            if (!declaration(false)) {
                error("Expected interface or structure member");
                recoverDeclaration();
            }
            if (cursor == begin) next();
        }
        require("}");
        stack.pop();
        types.add(type);
        if (name != null) add(name, type, type, "type");
        members.put(type, List.copyOf(fields));
        return fields;
    }

    private String arraySuffix(String type) {
        var shape = new StringBuilder(type);
        while (take("[")) {
            int start = token().start();
            int first = cursor;
            if (!at("]")) expression(2);
            shape.append('[');
            for (int i = first; i < cursor; i++) shape.append(tokens.get(i).text());
            shape.append(']');
            if (!require("]") && start == token().start()) break;
        }
        return shape.toString();
    }

    private void declarators(String type, String direction, Integer location, boolean global, Token name) {
        while (name != null) {
            String fullType = arraySuffix(type);
            if (take("=")) initializer();
            add(name, fullType, fullType + " " + name.text(), "variable");
            if (global && !direction.isEmpty()) ports.add(new Port(direction, name.text(), fullType, location, name.start(), name.end()));
            name = take(",") ? identifier("Expected variable name") : null;
        }
        require(";");
    }

    private void initializer() {
        if (!take("{")) {
            expression(2);
            return;
        }
        if (++nesting > 256) {
            error("Initializer nesting is too deep");
            recoverDeclaration();
        } else {
            while (!eof() && !at("}")) {
                initializer();
                if (!take(",")) break;
            }
            require("}");
        }
        nesting--;
    }

    private void function(String type, Token name) {
        var parameters = new ArrayList<Symbol>();
        var signature = new ArrayList<String>();
        if (at("void") && peek(1).text().equals(")")) next();
        else while (!eof() && !at(")") && !at("{") && !at(";")) {
            var qualifiers = new StringBuilder();
            while (QUALIFIERS.contains(word())) qualifiers.append(next().text()).append(' ');
            Token parameterType = identifier("Expected parameter type");
            if (parameterType == null) break;
            String fullType = arraySuffix(parameterType.text());
            Token parameter = token().kind() == WORD ? next() : null;
            if (parameter != null) {
                fullType = arraySuffix(fullType);
                parameters.add(new Symbol(parameter.text(), fullType, fullType + " " + parameter.text(), "variable", parameter.start()));
            }
            signature.add(qualifiers + fullType + (parameter == null ? "" : " " + parameter.text()));
            if (!take(",")) break;
        }
        require(")");
        add(name, type, type + " " + name.text() + "(" + String.join(", ", signature) + ")", "function");
        if (take("{")) block(parameters, previous().start());
        else require(";");
    }

    private void block(List<Symbol> initial, int start) {
        var locals = new ArrayList<>(initial);
        int index = scopes.size();
        stack.push(locals);
        while (!eof() && !at("}")) {
            int begin = cursor;
            statement();
            if (cursor == begin) next();
        }
        int end = token().start();
        require("}");
        stack.pop();
        scopes.add(index, new Scope(start, end, List.copyOf(locals)));
    }

    private void statement() {
        if (++nesting > 256) {
            error("Statement nesting is too deep");
            recoverDeclaration();
        } else {
            statementBody();
        }
        nesting--;
    }

    private void statementBody() {
        if (take(";")) return;
        if (take("{")) {
            block(List.of(), previous().start());
        } else if (take("if")) {
            condition();
            scopedStatement();
            if (take("else")) scopedStatement();
        } else if (take("while") || take("switch")) {
            condition();
            scopedStatement();
        } else if (take("do")) {
            scopedStatement();
            require("while");
            condition();
            require(";");
        } else if (take("for")) {
            int start = token().start();
            int index = scopes.size();
            var locals = new ArrayList<Symbol>();
            stack.push(locals);
            require("(");
            if (!declaration(false)) {
                if (!at(";")) expression(1);
                require(";");
            }
            if (!at(";")) expression(1);
            require(";");
            if (!at(")")) expression(1);
            require(")");
            scopedStatement();
            stack.pop();
            scopes.add(index, new Scope(start, token().start(), List.copyOf(locals)));
        } else if (take("case")) {
            expression(2);
            require(":");
        } else if (take("default")) {
            require(":");
        } else if (take("return")) {
            if (!at(";")) expression(1);
            require(";");
        } else if (take("break") || take("continue") || take("discard")) {
            require(";");
        } else if (!declaration(false)) {
            expression(1);
            require(";");
        }
    }

    private void scopedStatement() {
        if (at("{")) { statement(); return; }
        int start = token().start();
        int index = scopes.size();
        var locals = new ArrayList<Symbol>();
        stack.push(locals);
        statement();
        stack.pop();
        scopes.add(index, new Scope(start, token().start(), List.copyOf(locals)));
    }

    private void condition() {
        require("(");
        expression(1);
        require(")");
    }

    private void expression(int minimum) {
        if (++nesting > 256) {
            error("Expression nesting is too deep");
            if (!eof()) next();
        } else {
            expressionBody(minimum);
        }
        nesting--;
    }

    private void expressionBody(int minimum) {
        if (UNARY.contains(word())) {
            next();
            expression(15);
        } else if (take("(")) {
            expression(1);
            require(")");
        } else if (token().kind() == WORD) {
            Token name = next();
            if (!at("(") && !KEYWORDS.contains(name.text()) && !builtInType(name.text()) && !types.contains(name.text())
                    && !declaresVariable(name.text())) {
                unresolvedVariables.add(name);
            }
        } else if (token().kind() == NUMBER) {
            next();
        } else {
            error("Expected GLSL expression");
            return;
        }
        while (!eof()) {
            if (take("(")) {
                if (!at(")")) {
                    do expression(2); while (take(","));
                }
                require(")");
            } else if (take("[")) {
                if (!at("]")) expression(1);
                require("]");
            } else if (take(".")) {
                identifier("Expected member name");
            } else if (!(take("++") || take("--"))) {
                break;
            }
        }
        while (true) {
            int power = BINDING.getOrDefault(word(), 0);
            if (power < minimum) break;
            if (take("?")) {
                expression(1);
                require(":");
                expression(power);
            } else {
                next();
                expression(power == 2 ? power : power + 1);
            }
        }
    }

    private boolean declaresVariable(String name) {
        for (var scope : stack) {
            for (var symbol : scope.reversed()) {
                if (symbol.name.equals(name) && symbol.category.equals("variable")) return true;
            }
        }
        return false;
    }

    private boolean startsDeclaration() {
        if (word().equals("struct") || word().equals("precision") || QUALIFIERS.contains(word())) return true;
        if (token().kind() != WORD || KEYWORDS.contains(word())) return false;
        if (peek(1).kind() == WORD && !KEYWORDS.contains(peek(1).text())) return true;
        if (!builtInType(word()) && !types.contains(word())) return false;
        int look = 1;
        while (peek(look).text().equals("[")) {
            int balance = 1;
            while (!peek(++look).text().isEmpty() && balance != 0) {
                if (peek(look).text().equals("[")) balance++;
                if (peek(look).text().equals("]")) balance--;
                if (balance == 0) { look++; break; }
            }
        }
        return peek(look).kind() == WORD;
    }

    private void recoverDeclaration() {
        while (!eof() && !at("}") && !take(";")) {
            if (startsDeclaration()) return;
            next();
        }
    }

    private void add(Token name, String type, String signature, String category) {
        stack.peek().add(new Symbol(name.text(), type, signature, category, name.start()));
    }

    private Token identifier(String message) {
        if (token().kind() == WORD && !KEYWORDS.contains(word())) return next();
        error(message);
        return null;
    }

    private boolean require(String expected) {
        if (take(expected)) return true;
        if (expected.equals(";") && cursor > 0) {
            Token previous = previous();
            int start = Math.max(previous.start(), previous.end() - 1);
            problems.add(new Problem(start, previous.end(), "Expected ';'"));
        } else {
            error("Expected '" + expected + "'");
        }
        return false;
    }

    private void error(String message) {
        Token token = token();
        int start = token.start();
        if (eof() && start > 0) start--;
        problems.add(new Problem(start, token.end(), message));
    }

    private Token peek(int delta) { return tokens.get(Math.min(cursor + delta, tokens.size() - 1)); }
    private Token token() { return peek(0); }
    private Token previous() { return tokens.get(cursor - 1); }
    private Token next() { return eof() ? token() : tokens.get(cursor++); }
    private String word() { return token().text(); }
    private boolean at(String expected) { return word().equals(expected); }
    private boolean eof() { return word().isEmpty(); }
    private boolean take(String word) { if (!at(word)) return false; next(); return true; }
}
