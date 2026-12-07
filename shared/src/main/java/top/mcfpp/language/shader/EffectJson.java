package top.mcfpp.language.shader;

import com.google.gson.JsonParser;
import java.util.*;
import java.util.regex.Pattern;
import static top.mcfpp.language.shader.GlslParser.Problem;

final class EffectJson {
    enum Type { OBJECT, ARRAY, STRING, NUMBER, BOOLEAN, NULL, MISSING }
    record Property(Node key, Node value) {}
    record Node(Type type, int start, int end, String text, List<Property> properties, List<Node> items) {
        Node property(String name) {
            return properties.stream().filter(p -> p.key.text.equals(name)).map(Property::value).findFirst().orElse(null);
        }
        boolean contains(int offset) { return start <= offset && offset <= end; }
    }

    final Node root;
    final List<Problem> problems = new ArrayList<>();
    private static final Pattern TOKEN = Pattern.compile(
            "\\s+|\"(?:[^\"\\\\\\p{Cntrl}]|\\\\(?:[\"\\\\/bfnrt]|u[0-9a-fA-F]{4}))*\"?|"
            + "-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?|true|false|null|[{}\\[\\]:,]|\\S");
    private record Token(String text, int start, int end) {}
    private final List<Token> tokens = new ArrayList<>();
    private int cursor;
    private int depth;

    EffectJson(String text) {
        var matcher = TOKEN.matcher(text);
        while (matcher.find()) {
            if (!matcher.group().isBlank()) tokens.add(new Token(matcher.group(), matcher.start(), matcher.end()));
        }
        tokens.add(new Token("", text.length(), text.length()));
        root = value();
        if (!at("")) problem("Unexpected JSON content");
    }

    private Node value() {
        if (at("{") || at("[")) {
            if (++depth > 128) {
                problem("JSON nesting is too deep");
                depth--;
                return leaf(Type.MISSING, next(), "");
            }
            Node node = composite(at("{"));
            depth--;
            return node;
        }
        Token token = token();
        if (token.text.startsWith("\"")) return string();
        if (take("true") || take("false")) return leaf(Type.BOOLEAN, token, token.text);
        if (take("null")) return leaf(Type.NULL, token, token.text);
        if (!token.text.isEmpty() && (Character.isDigit(token.text.charAt(0)) || token.text.charAt(0) == '-') && !token.text.equals("-")) {
            next();
            return leaf(Type.NUMBER, token, token.text);
        }
        problem("Expected a JSON value");
        if (!at("") && !at("}") && !at("]") && !at(",")) next();
        return new Node(Type.MISSING, token.start, token.start, "", List.of(), List.of());
    }

    private Node composite(boolean object) {
        var start = next();
        var properties = new ArrayList<Property>();
        var items = new ArrayList<Node>();
        var keys = new HashSet<String>();
        String end = object ? "}" : "]";
        while (!at(end) && !at("")) {
            int before = cursor;
            if (object) {
                if (token().text.startsWith("\"")) {
                    Node key = string();
                    if (!keys.add(key.text)) problems.add(new Problem(key.start, key.end, "Duplicate JSON property " + key.text));
                    require(":");
                    properties.add(new Property(key, value()));
                } else problem("Expected a quoted JSON property name");
            } else items.add(value());
            if (!take(",")) {
                if (cursor == before) break;
                if (!at(end) && !at("")) problem("Expected ','");
            } else if (at(end)) problem("Trailing comma in JSON");
        }
        int finish = at(end) ? token().end : token().start;
        require(end);
        return new Node(object ? Type.OBJECT : Type.ARRAY, start.start, finish, "", List.copyOf(properties), List.copyOf(items));
    }

    private Node string() {
        var token = next();
        if (token.text.length() < 2 || !token.text.endsWith("\"")) {
            problems.add(new Problem(token.start, token.end, "Unterminated JSON string"));
            return leaf(Type.STRING, token, token.text.substring(1));
        }
        try { return leaf(Type.STRING, token, JsonParser.parseString(token.text).getAsString()); }
        catch (RuntimeException invalid) {
            problems.add(new Problem(token.start, token.end, "Invalid JSON string"));
            return leaf(Type.STRING, token, token.text.substring(1, token.text.length() - 1));
        }
    }

    private static Node leaf(Type type, Token token, String text) {
        return new Node(type, token.start, token.end, text, List.of(), List.of());
    }

    private Token token() { return tokens.get(cursor); }
    private Token next() { Token token = token(); if (!at("")) cursor++; return token; }
    private boolean at(String value) { return token().text.equals(value); }
    private boolean take(String value) { if (!at(value)) return false; next(); return true; }
    private void require(String value) { if (!take(value)) problem("Expected '" + value + "'"); }
    private void problem(String message) {
        var token = token();
        problems.add(new Problem(token.start == token.end ? Math.max(0, token.start - 1) : token.start, token.end, message));
    }
}
