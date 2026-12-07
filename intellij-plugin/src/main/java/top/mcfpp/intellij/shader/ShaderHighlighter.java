package top.mcfpp.intellij.shader;

import com.intellij.lexer.Lexer;
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors;
import com.intellij.openapi.editor.colors.TextAttributesKey;
import com.intellij.openapi.fileTypes.SyntaxHighlighter;
import com.intellij.openapi.fileTypes.SyntaxHighlighterBase;
import com.intellij.openapi.fileTypes.SyntaxHighlighterFactory;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.tree.IElementType;
import org.jetbrains.annotations.NotNull;

import java.util.Map;

public final class ShaderHighlighter extends SyntaxHighlighterFactory {
    private static final Map<IElementType, TextAttributesKey> COLORS = Map.of(
            ShaderLexer.COMMENT, DefaultLanguageHighlighterColors.LINE_COMMENT,
            ShaderLexer.KEYWORD, DefaultLanguageHighlighterColors.KEYWORD,
            ShaderLexer.TYPE, DefaultLanguageHighlighterColors.CLASS_NAME,
            ShaderLexer.DIRECTIVE, DefaultLanguageHighlighterColors.METADATA,
            ShaderLexer.NUMBER, DefaultLanguageHighlighterColors.NUMBER,
            ShaderLexer.STRING, DefaultLanguageHighlighterColors.STRING,
            ShaderLexer.OPERATOR, DefaultLanguageHighlighterColors.OPERATION_SIGN);

    @Override public @NotNull SyntaxHighlighter getSyntaxHighlighter(Project project, VirtualFile file) {
        return new SyntaxHighlighterBase() {
            @Override public @NotNull Lexer getHighlightingLexer() { return new ShaderLexer(); }
            @Override public TextAttributesKey @NotNull [] getTokenHighlights(IElementType type) { return pack(COLORS.get(type)); }
        };
    }
}
