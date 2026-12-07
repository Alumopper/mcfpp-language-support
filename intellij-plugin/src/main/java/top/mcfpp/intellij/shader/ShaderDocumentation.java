package top.mcfpp.intellij.shader;

import com.intellij.lang.documentation.AbstractDocumentationProvider;
import com.intellij.openapi.editor.Editor;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.psi.impl.light.LightElement;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;
import org.jetbrains.annotations.NotNull;

public final class ShaderDocumentation extends AbstractDocumentationProvider {
    private static final Parser MARKDOWN = Parser.builder().build();
    private static final HtmlRenderer HTML = HtmlRenderer.builder().escapeHtml(true).sanitizeUrls(true).build();

    static final class Entry extends LightElement {
        private final String text;
        Entry(PsiFile file, String text) {
            super(file.getManager(), file.getLanguage());
            this.text = text;
        }
        @Override public String toString() { return "Minecraft shader documentation"; }
    }

    @Override public PsiElement getCustomDocumentationElement(@NotNull Editor editor, @NotNull PsiFile file, PsiElement contextElement, int offset) {
        var information = ShaderNavigation.information(file, offset);
        return information == null ? null : new Entry(file, information.markdown());
    }

    @Override public PsiElement getDocumentationElementForLookupItem(PsiManager manager, Object object, PsiElement element) {
        return object instanceof Entry entry ? entry : null;
    }

    @Override public String generateDoc(PsiElement element, PsiElement originalElement) {
        return element instanceof Entry entry ? HTML.render(MARKDOWN.parse(entry.text)) : null;
    }
}
