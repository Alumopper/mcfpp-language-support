package top.mcfpp.intellij.lang;

import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiFile;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/** Small type-name helpers for editor features that do not need compiler-level type checking. */
final class McfppTypes {
    private McfppTypes() {
    }

    static @Nullable String nbtArgument(@Nullable String type) {
        if (type == null || !type.endsWith(">")) return null;
        if (type.startsWith("NBTRef<") || type.startsWith("NBTView<")) {
            return type.substring(type.indexOf('<') + 1, type.length() - 1).strip();
        }
        return null;
    }

    static @Nullable String indexType(@Nullable String type) {
        var vector = top.mcfpp.language.VectorTypes.parse(type);
        if (vector != null) return vector.component();
        String value = nbtArgument(type);
        if (value == null || !type.startsWith("NBTRef<")) return null;
        String element = switch (value) {
            case "ByteArray" -> "byte";
            case "IntArray" -> "int";
            case "LongArray" -> "long";
            default -> {
                int open = value.indexOf('<');
                if (open < 0 || !value.endsWith(">")) yield null;
                var args = top.mcfpp.language.StructuralTypes.split(value.substring(open + 1, value.length() - 1), ',');
                yield switch (value.substring(0, open).strip()) {
                    case "list", "dict", "map" -> args.isEmpty() ? null : args.getLast();
                    default -> null;
                };
            }
        };
        return element == null ? null : "NBTRef<" + element + ">";
    }

    static int lastTokenOffset(String source, com.intellij.psi.tree.IElementType type) {
        int offset = -1;
        for (var token : McfppTokenScanner.lex(source).tokens()) {
            if (token.type() == type) offset = token.start();
        }
        return offset;
    }

    static int memberSeparator(String source) {
        int offset = -1;
        int depth = 0;
        for (var token : McfppTokenScanner.lex(source).tokens()) {
            switch (token.text()) {
                case "(", "[", "{", "<" -> depth++;
                case ")", "]", "}", ">" -> depth--;
                case ".", "?." -> { if (depth == 0) offset = token.end() - 1; }
                default -> { }
            }
        }
        return offset;
    }

    static @Nullable String memberReceiver(PsiFile file, int dot) {
        CharSequence source = file.getViewProvider().getContents();
        String receiver = top.mcfpp.language.MemberExpressions.receiverBefore(source, dot);
        if (receiver == null) return null;
        int end = dot > 0 && source.charAt(dot - 1) == '?' ? dot - 1 : dot;
        while (end > 0 && Character.isWhitespace(source.charAt(end - 1))) end--;
        int start = end - receiver.length();
        for (var token : McfppTokenScanner.lex(receiver).tokens()) {
            if (token.type() == McfppTokenTypes.COLON &&
                    McfppDeclarationSyntax.isAnnotationColon(source, start + token.start()))
                return receiver.substring(token.end()).strip();
        }
        return receiver;
    }

    static int assignmentOffset(String source) {
        for (var token : McfppTokenScanner.lex(source).tokens()) {
            if (token.type() == McfppTokenTypes.OPERATOR && token.text().equals("=")) return token.start();
        }
        return -1;
    }

    static int genericOffset(String source) {
        for (var token : McfppTokenScanner.lex(source).tokens()) {
            if (token.type() == McfppTokenTypes.OPERATOR && token.text().equals("<")) return token.start();
        }
        return -1;
    }

    static int annotationOffset(String source) {
        for (var token : McfppTokenScanner.lex(source).tokens()) {
            if (token.type() == McfppTokenTypes.COLON) return token.start();
            if (token.type() == McfppTokenTypes.OPERATOR && token.text().equals("=")) break;
        }
        return -1;
    }

    static @Nullable String declaredType(McfppSymbol symbol) {
        String signature = symbol.signature();
        int assignment = assignmentOffset(signature);
        String initializer = assignment >= 0 ? signature.substring(assignment + 1).strip() : "";
        if (initializer.endsWith(";")) initializer = initializer.substring(0, initializer.length() - 1).stripTrailing();
        if (assignment >= 0) signature = signature.substring(0, assignment).stripTrailing();
        int annotation = annotationOffset(signature);
        if (annotation < 0) {
            if ("<lambda>".equals(symbol.owner())) return null;
            String builtin = top.mcfpp.language.EntityBuiltins.factoryType(initializer);
            if (builtin != null) return builtin;
            String reference = top.mcfpp.language.NbtBuiltins.referenceFactoryType(initializer);
            if (reference != null) return reference;
            return symbol.kind() == McfppSymbolKind.PARAMETER &&
                    signature.matches("[A-Za-z_$][A-Za-z0-9_$]*(?:\\s*=.*)?") ? "type" : null;
        }
        return typeText(signature.substring(annotation + 1));
    }

    static @Nullable String typeText(String text) {
        var tokens = McfppTokenScanner.lex(text).tokens();
        if (tokens.isEmpty()) return null;
        int depth = 0;
        for (var token : tokens) {
            switch (token.text()) {
                case "(", "[", "{", "<" -> depth++;
                case ")", "]", "}", ">" -> depth--;
                case ";", "=" -> { if (depth == 0) return text.substring(0, token.start()).strip(); }
                default -> { }
            }
        }
        return text.substring(tokens.getFirst().start(), tokens.getLast().end()).strip();
    }

    static @Nullable String receiverType(String expression, McfppFileModel model, int offset) {
        expression = expression.strip();
        String reference = top.mcfpp.language.NbtBuiltins.referenceFactoryType(expression);
        if (reference != null) return reference;
        if (expression.startsWith("{") && expression.endsWith("}")) return "nbt";
        String literalType = stringLiteralType(expression);
        if (literalType != null) return literalType;
        String mergeReceiver = top.mcfpp.language.MemberExpressions.calledMemberReceiver(expression, "merge");
        if (mergeReceiver != null && "nbt".equals(receiverType(mergeReceiver, model, offset))) return "nbt";
        if (expression.strip().startsWith("@")) return "entity";
        String[] parts = expression.strip().split("\\s*\\.\\s*");
        String type = McfppNames.canonical(parts[0]);
        var locals = model.visibleLocalSymbols(type, offset);
        if (!locals.isEmpty()) {
            type = declaredType(locals.getFirst());
            if (type == null) {
                String signature = locals.getFirst().signature();
                    int assignment = assignmentOffset(signature);
                if (assignment >= 0) {
                    String value = signature.substring(assignment + 1).strip();
                    String factoryOwner = top.mcfpp.language.MemberExpressions.calledMemberReceiver(value, "new");
                    String stringType = stringLiteralType(value);
                    if (factoryOwner != null) type = factoryOwner;
                    else if (stringType != null) type = stringType;
                    else if (!value.equals(expression) && "nbt".equals(receiverType(value, model, locals.getFirst().nameOffset()))) type = "nbt";
                    else if (value.startsWith("@")) type = "entity";
                    else if (value.matches("[\\w.]+") && !value.equals(expression))
                        type = receiverType(value, model, locals.getFirst().nameOffset());
                    else {
                        var summon = java.util.regex.Pattern.compile(
                                "([\\w.]+)\\s*\\.\\s*summon\\s*\\(").matcher(value);
                        if (summon.find()) {
                            String owner = receiverType(summon.group(1), model, locals.getFirst().nameOffset());
                            if (owner != null) type = "EntityRef<" + owner.substring(owner.lastIndexOf(':') + 1) + ">";
                        } else {
                            var constructor = java.util.regex.Pattern.compile(
                                    "(?:[\\w.]*:)?([A-Za-z_$][\\w$]*)\\s*(?:<[^<>]*>)?\\s*\\(").matcher(value);
                            if (constructor.find() && model.symbols().stream().anyMatch(it -> it.kind().isType() && it.name().equals(constructor.group(1)))) {
                                type = constructor.group(1);
                            }
                        }
                    }
                }
            }
            if (type == null) return null;
        }
        for (int i = 1; i < parts.length; i++) {
            if ("summon".equals(parts[i]) && isEntityTemplate(model, type)) {
                type = "EntityRef<" + type.substring(type.lastIndexOf(':') + 1) + ">";
                continue;
            }
            var member = top.mcfpp.language.EntityBuiltins.member(type, parts[i]);
            if (member == null) return null;
            type = member.type();
        }
        return type;
    }

    private static @Nullable String stringLiteralType(String expression) {
        if (expression.length() < 2 || expression.charAt(0) != '"' && expression.charAt(0) != '\'') return null;
        McfppLexer lexer = new McfppLexer();
        lexer.start(expression);
        if (lexer.getTokenType() != McfppTokenTypes.STRING) return null;
        int end = lexer.getTokenEnd();
        lexer.advance();
        if (lexer.getTokenType() == McfppTokenTypes.INTERPOLATION_DELIMITER) return "text";
        return end == expression.length() ? "string" : null;
    }

    /** Whether the model declares {@code type} with the compiler's `entity` template keyword. */
    static boolean isEntityTemplate(McfppFileModel model, String type) {
        String simple = type.substring(type.lastIndexOf(':') + 1).strip();
        return model.symbols().stream().anyMatch(symbol ->
                symbol.kind() == McfppSymbolKind.TYPE && symbol.name().equals(simple) &&
                        symbol.signature().stripLeading().matches("(?s)^(?:(?:final|abstract)\\s+)?entity\\b.*"));
    }

    static List<String> parameterTypes(McfppSymbol symbol) {
        McfppCallableInfo callable = McfppCallableInfo.from(symbol);
        return callable.parameters().stream()
                .map(range -> parameterType(callable.signature(), range))
                .toList();
    }

    private static String parameterType(String signature, TextRange range) {
        String parameter = McfppParameterSyntax.declaration(range.substring(signature)).text().strip();
        int assignment = assignmentOffset(parameter);
        if (assignment >= 0) parameter = parameter.substring(0, assignment).stripTrailing();
        int annotation = annotationOffset(parameter);
        String type = typeText(annotation < 0 ? parameter : parameter.substring(annotation + 1));
        return type == null ? "any" : type;
    }

    private static int wordIndex(String text, String word) {
        for (int index = 0; index <= text.length() - word.length(); index++) {
            if (!text.regionMatches(index, word, 0, word.length())) continue;
            boolean left = index == 0 || !Character.isUnicodeIdentifierPart(text.charAt(index - 1));
            int end = index + word.length();
            boolean right = end == text.length() || !Character.isUnicodeIdentifierPart(text.charAt(end));
            if (left && right) return index;
        }
        return -1;
    }
}
