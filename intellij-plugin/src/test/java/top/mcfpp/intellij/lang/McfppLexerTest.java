package top.mcfpp.intellij.lang;

import com.intellij.lexer.Lexer;
import com.intellij.psi.tree.IElementType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class McfppLexerTest {
    @Test
    void escapedIdentifiersKeepTheirSourceRangesAndRecoverAtTheNextLine() {
        String source = "var `data`: int\nvar `a.b: // \" field`: int\nvar `unfinished\nvar after: int";
        List<Token> tokens = tokens(source);
        assertEquals(McfppTokenTypes.IDENTIFIER, typeOf(tokens, "`data`"));
        assertEquals(McfppTokenTypes.IDENTIFIER, typeOf(tokens, "`a.b: // \" field`"));
        assertEquals(McfppTokenTypes.BAD_CHARACTER, typeOf(tokens, "`unfinished"));
        assertEquals(McfppTokenTypes.IDENTIFIER, typeOf(tokens, "after"));
        assertEquals("`data`", McfppNames.spelling("data"));
        assertEquals("a.b: // \" field", McfppNames.canonical("`a.b: // \" field`"));
    }

    @Test
    void lexesNestedInterpolationAndRestartsInsideExpressions() {
        String source = "\"prefix ${echo({key: \"${value}\"})} suffix\"";
        List<Token> tokens = tokens(source);
        assertEquals(McfppTokenTypes.STRING, typeOf(tokens, "\"prefix "));
        assertEquals(McfppTokenTypes.INTERPOLATION_DELIMITER, typeOf(tokens, "${"));
        assertEquals(McfppTokenTypes.IDENTIFIER, typeOf(tokens, "echo"));
        assertEquals(McfppTokenTypes.LEFT_BRACE, typeOf(tokens, "{"));
        assertEquals(McfppTokenTypes.IDENTIFIER, typeOf(tokens, "value"));
        assertEquals(McfppTokenTypes.STRING, typeOf(tokens, " suffix\""));
        assertEquals(List.of(new Token(McfppTokenTypes.STRING, "\"\\${literal}\"")), tokens("\"\\${literal}\""));

        Lexer lexer = new McfppLexer();
        lexer.start(source);
        int offset = source.indexOf("value");
        while (lexer.getTokenStart() < offset) lexer.advance();
        lexer.start(source, offset, source.length(), lexer.getState());
        assertEquals(McfppTokenTypes.IDENTIFIER, lexer.getTokenType());
        lexer.advance();
        assertEquals(McfppTokenTypes.INTERPOLATION_DELIMITER, lexer.getTokenType());
        assertEquals(McfppTokenTypes.IDENTIFIER, typeOf(tokens("\"\"\"${incomplete"), "incomplete"));
    }

    @Test
    void recognizesVersionDirectivesAndKeepsArithmeticDistinctFromCommands() {
        List<Token> tokens = tokens("""
                #if MC >= 26.3
                var x = -12 /3
                x += 2
                x -= 1
                x *= 3
                x /= 2
                x %= 4
                #elif MC >= 26.1
                #else
                #endif
                // #ifdef ordinary comment
                /say hello
                """);
        for (String directive : List.of("#if MC >= 26.3", "#elif MC >= 26.1", "#else", "#endif")) {
            assertEquals(McfppTokenTypes.VERSION_DIRECTIVE, typeOf(tokens, directive));
        }
        for (String operator : List.of("-", "/", "+=", "-=", "*=", "/=", "%=")) {
            assertEquals(McfppTokenTypes.OPERATOR, typeOf(tokens, operator));
        }
        assertEquals(McfppTokenTypes.COMMENT, typeOf(tokens, "// #ifdef ordinary comment"));
        assertEquals(McfppTokenTypes.COMMAND, typeOf(tokens, "/say hello"));
        assertEquals(McfppTokenTypes.DOC_COMMENT, typeOf(tokens("/// #if MC >= 26.3\n/// #endif"), "/// #if MC >= 26.3\n/// #endif"));
    }

    @Test
    void recognizesCommandBlocksAndOrdinarySlashStatements() {
        String source = "func main() {\n/{\nsay hello\n/count += 1\n}\n}";
        List<Token> tokens = tokens(source);
        assertEquals(McfppTokenTypes.COMMAND_BLOCK_OPEN, typeOf(tokens, "/{"));
        assertEquals(McfppTokenTypes.COMMAND, typeOf(tokens, "say hello"));
        assertEquals(McfppTokenTypes.OPERATOR, typeOf(tokens, "+="));
        long commands = tokens.stream().filter(token -> token.type() == McfppTokenTypes.COMMAND).count();
        assertEquals(1, commands);
    }

    @Test
    void recognizesLanguageSpecificTokenCategories() {
        String source = """
                /// docs
                public data Example {
                    @From("top.mcfpp.Mni")
                    var enabled: bool = true
                    /execute as @a run say hello
                }
                """;

        List<Token> tokens = tokens(source);

        assertEquals(McfppTokenTypes.DOC_COMMENT, typeOf(tokens, "/// docs"));
        assertEquals(McfppTokenTypes.MODIFIER_KEYWORD, typeOf(tokens, "public"));
        assertEquals(McfppTokenTypes.DECLARATION_KEYWORD, typeOf(tokens, "data"));
        assertEquals(McfppTokenTypes.ANNOTATION, typeOf(tokens, "@From"));
        assertEquals(McfppTokenTypes.TYPE_KEYWORD, typeOf(tokens, "bool"));
        assertEquals(McfppTokenTypes.BOOLEAN_LITERAL, typeOf(tokens, "true"));
        assertEquals(McfppTokenTypes.COMMAND, typeOf(tokens, "/execute as @a run say hello"));
        assertEquals(McfppTokenTypes.LEFT_BRACE, typeOf(tokens, "{"));
        assertEquals(McfppTokenTypes.RIGHT_BRACE, typeOf(tokens, "}"));
    }

    @Test
    void highlightsEntityDeclarationsAndQuotedValuesAsLanguageTokens() {
        List<Token> tokens = tokens("entity StoneDisplay { var item: string = \"stone\" }");
        assertEquals(McfppTokenTypes.DECLARATION_KEYWORD, typeOf(tokens, "entity"));
        assertEquals(McfppTokenTypes.STRING, typeOf(tokens, "\"stone\""));
        assertEquals(McfppSyntaxHighlighter.DECLARATION_KEYWORD,
                new McfppSyntaxHighlighter().getTokenHighlights(typeOf(tokens, "entity"))[0]);
    }

    @Test
    void distinguishesSelectorsFromAnnotationsOutsideCommands() {
        List<Token> tokens = tokens("@e @Custom vec3 null 1..5 2.5f");

        assertEquals(McfppTokenTypes.TARGET_SELECTOR, typeOf(tokens, "@e"));
        assertEquals(McfppTokenTypes.ANNOTATION, typeOf(tokens, "@Custom"));
        assertEquals(McfppTokenTypes.TYPE_KEYWORD, typeOf(tokens, "vec3"));
        assertEquals(McfppTokenTypes.NULL_LITERAL, typeOf(tokens, "null"));
        assertEquals(McfppTokenTypes.OPERATOR, typeOf(tokens, ".."));
        assertEquals(McfppTokenTypes.NUMBER, typeOf(tokens, "2.5f"));
    }

    private static IElementType typeOf(List<Token> tokens, String text) {
        return tokens.stream().filter(token -> token.text().equals(text)).findFirst().orElseThrow().type();
    }

    private static List<Token> tokens(String source) {
        Lexer lexer = new McfppLexer();
        lexer.start(source);
        List<Token> tokens = new ArrayList<>();
        while (lexer.getTokenType() != null) {
            if (lexer.getTokenType() != McfppTokenTypes.WHITE_SPACE) {
                tokens.add(new Token(
                        lexer.getTokenType(),
                        source.substring(lexer.getTokenStart(), lexer.getTokenEnd())
                ));
            }
            lexer.advance();
        }
        return tokens;
    }

    private record Token(IElementType type, String text) {
    }
}
