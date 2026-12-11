package top.mcfpp.intellij.lang;

import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import top.mcfpp.antlr.mcfppLexer;
import top.mcfpp.antlr.mcfppParser;
import top.mcfpp.syntax.DeclaredTypeSyntax;

import java.util.List;
import java.util.Set;
import java.util.HashSet;

/** Distinguishes declaration annotations from qualified names sharing the colon token. */
final class McfppDeclarationSyntax {
    private static final Set<String> DECLARATIONS = Set.of("var", "const", "external", "data", "entity", "enum");

    static boolean isAnnotationColon(CharSequence source, int offset) {
        List<McfppSourceTokens.Token> tokens = McfppSourceTokens.lex(source.subSequence(0, offset).toString())
                .stream().filter(token -> !token.trivia()).toList();
        return isAnnotationAfter(tokens, tokens.size() - 1);
    }

    record Colons(Set<Integer> annotations, Set<Integer> qualifiers) {}

    static Colons colons(CharSequence source) {
        String text = source.toString();
        if (text.indexOf(':') < 0) return new Colons(Set.of(), Set.of());
        List<McfppSourceTokens.Token> tokens = McfppSourceTokens.lex(text).stream()
                .filter(token -> !token.trivia()).toList();
        Set<Integer> result = new HashSet<>();
        Set<Integer> qualifiers = new HashSet<>();
        for (int index = 0; index < tokens.size(); index++) {
            if (tokens.get(index).type() == McfppTokenTypes.COLON && isAnnotationAfter(tokens, index - 1)) {
                result.add(tokens.get(index).start());
            }
        }
        var lexer = new mcfppLexer(CharStreams.fromString(text));
        lexer.removeErrorListeners();
        var parser = new mcfppParser(new CommonTokenStream(lexer));
        parser.removeErrorListeners();
        parser.enableEditorRecovery();
        int[] offsets = utf16Offsets(text);
        DeclaredTypeSyntax.visitTokens(parser.compilationUnit(), node -> {
            var token = node.getSymbol();
            if (token.getType() != mcfppParser.COLON || token.getStartIndex() < 0) return;
            int offset = offsets == null ? token.getStartIndex() : offsets[token.getStartIndex()];
            switch (node.getParent()) {
                case mcfppParser.ClassNameContext ignored -> qualifiers.add(offset);
                case mcfppParser.NamespaceIDContext ignored -> qualifiers.add(offset);
                case mcfppParser.ImportTypeContext ignored -> qualifiers.add(offset);
                case mcfppParser.CompoundDeclarationContext ignored -> result.add(offset);
                default -> { }
            }
        });
        result.removeAll(qualifiers);
        return new Colons(Set.copyOf(result), Set.copyOf(qualifiers));
    }

    private static int[] utf16Offsets(String source) {
        int count = source.codePointCount(0, source.length());
        if (count == source.length()) return null;
        int[] offsets = new int[count];
        int offset = 0;
        for (int index = 0; index < count; index++) {
            offsets[index] = offset;
            offset += Character.charCount(source.codePointAt(offset));
        }
        return offsets;
    }

    static boolean endsWithValueDeclarationName(CharSequence source) {
        List<McfppSourceTokens.Token> tokens = McfppSourceTokens.lex(source.toString()).stream()
                .filter(token -> !token.trivia()).toList();
        int last = tokens.size() - 1;
        if (last < 1 || tokens.get(last).type() != McfppTokenTypes.IDENTIFIER ||
                List.of("data", "entity", "enum").contains(tokens.get(last - 1).text())) return false;
        return isAnnotationAfter(tokens, last);
    }

    private static boolean isAnnotationAfter(List<McfppSourceTokens.Token> tokens, int last) {
        if (last < 0) return false;
        var name = tokens.get(last);
        if (name.type() == McfppTokenTypes.RIGHT_PARENTHESIS) return true;
        if (name.type() != McfppTokenTypes.IDENTIFIER || last == 0) return false;
        String before = tokens.get(last - 1).text();
        if (DECLARATIONS.contains(before)) return true;
        if (!List.of("(", ",", "<", "var").contains(before)) return false;
        for (int index = last - 1; index >= 0; index--) {
            String text = tokens.get(index).text();
            if (text.equals("func") || text.equals("new") || text.equals("constructor") || text.equals("data") || text.equals("entity") || text.equals("context")) return true;
            if (List.of("{", "}", ";").contains(text)) return false;
        }
        return false;
    }
}
