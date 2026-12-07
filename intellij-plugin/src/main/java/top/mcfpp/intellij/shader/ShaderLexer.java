package top.mcfpp.intellij.shader;

import com.intellij.lexer.LexerBase;
import com.intellij.psi.TokenType;
import com.intellij.psi.tree.IElementType;
import org.jetbrains.annotations.NotNull;
import top.mcfpp.language.shader.GlslLexer;
import top.mcfpp.language.shader.GlslParser;

import java.util.List;

final class ShaderLexer extends LexerBase {
    static final IElementType COMMENT = type("comment");
    static final IElementType KEYWORD = type("keyword");
    static final IElementType TYPE = type("type");
    static final IElementType WORD = type("identifier");
    static final IElementType DIRECTIVE = type("directive");
    static final IElementType NUMBER = type("number");
    static final IElementType STRING = type("string");
    static final IElementType OPERATOR = type("operator");
    private List<GlslLexer.Token> tokens = List.of();
    private CharSequence buffer = "";
    private int start;
    private int end;
    private int cursor;

    @Override public void start(@NotNull CharSequence text, int startOffset, int endOffset, int state) {
        buffer = text;
        start = startOffset;
        end = endOffset;
        cursor = 0;
        tokens = GlslLexer.lex(text.subSequence(start, end));
    }

    @Override public int getState() { return 0; }

    @Override public IElementType getTokenType() {
        if (cursor >= tokens.size()) return null;
        var token = tokens.get(cursor);
        return switch (token.kind()) {
            case SPACE -> TokenType.WHITE_SPACE;
            case COMMENT -> COMMENT;
            case DIRECTIVE -> DIRECTIVE;
            case NUMBER -> NUMBER;
            case STRING -> STRING;
            case OPERATOR -> OPERATOR;
            case INVALID -> TokenType.BAD_CHARACTER;
            case WORD -> GlslParser.builtInType(token.text()) ? TYPE :
                    GlslParser.KEYWORDS.contains(token.text()) || GlslParser.QUALIFIERS.contains(token.text()) ? KEYWORD : WORD;
        };
    }

    @Override public int getTokenStart() { return cursor < tokens.size() ? start + tokens.get(cursor).start() : end; }
    @Override public int getTokenEnd() { return cursor < tokens.size() ? start + tokens.get(cursor).end() : end; }
    @Override public void advance() { cursor++; }
    @Override public @NotNull CharSequence getBufferSequence() { return buffer; }
    @Override public int getBufferEnd() { return end; }

    private static IElementType type(String name) { return new IElementType(name, ShaderFileType.LANGUAGE); }
}
