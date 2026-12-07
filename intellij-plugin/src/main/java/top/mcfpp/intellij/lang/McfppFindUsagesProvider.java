package top.mcfpp.intellij.lang;

import com.intellij.lang.cacheBuilder.DefaultWordsScanner;
import com.intellij.lang.cacheBuilder.WordOccurrence;
import com.intellij.lang.cacheBuilder.WordsScanner;
import com.intellij.lang.findUsages.FindUsagesProvider;
import com.intellij.psi.PsiElement;
import com.intellij.psi.tree.TokenSet;
import com.intellij.util.Processor;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public final class McfppFindUsagesProvider implements FindUsagesProvider {
    @Override
    public @Nullable WordsScanner getWordsScanner() {
        return new DefaultWordsScanner(
                new McfppLexer(),
                TokenSet.create(McfppTokenTypes.IDENTIFIER),
                TokenSet.create(McfppTokenTypes.COMMENT, McfppTokenTypes.DOC_COMMENT, McfppTokenTypes.VERSION_DIRECTIVE),
                TokenSet.create(McfppTokenTypes.STRING)
        ) {
            @Override
            public int getVersion() {
                return super.getVersion() + 1;
            }

            @Override
            public void processWords(@NotNull CharSequence text, @NotNull Processor<? super WordOccurrence> processor) {
                super.processWords(text, occurrence -> {
                    int start = occurrence.getStart(), end = occurrence.getEnd();
                    if (occurrence.getKind() != WordOccurrence.Kind.CODE || end <= start + 2 ||
                            text.charAt(start) != '`' || text.charAt(end - 1) != '`') return processor.process(occurrence);
                    // Search indexes need both the canonical identifier and the individual words in it.
                    var kind = occurrence.getKind();
                    occurrence.init(text, start + 1, end - 1, kind);
                    return processor.process(occurrence) &&
                            stripWords(processor, text, start + 1, end - 1, kind, occurrence, false);
                });
            }
        };
    }

    @Override
    public boolean canFindUsagesFor(@NotNull PsiElement psiElement) {
        return psiElement instanceof McfppNamedElement;
    }

    @Override
    public @Nullable String getHelpId(@NotNull PsiElement psiElement) {
        return null;
    }

    @Override
    public @NotNull String getType(@NotNull PsiElement element) {
        McfppSymbol symbol = symbol(element);
        return symbol == null ? "declaration" : symbol.kind().presentableName();
    }

    @Override
    public @NotNull String getDescriptiveName(@NotNull PsiElement element) {
        return element instanceof McfppNamedElement named && named.getName() != null ? named.getName() : element.getText();
    }

    @Override
    public @NotNull String getNodeText(@NotNull PsiElement element, boolean useFullName) {
        McfppSymbol symbol = symbol(element);
        if (symbol == null) return getDescriptiveName(element);
        return useFullName ? symbol.qualifiedName() : symbol.signature();
    }

    private static McfppSymbol symbol(PsiElement element) {
        if (!(element.getContainingFile() instanceof McfppFile file)) return null;
        return McfppFileModels.get(file).declarationAt(element.getTextOffset());
    }
}
