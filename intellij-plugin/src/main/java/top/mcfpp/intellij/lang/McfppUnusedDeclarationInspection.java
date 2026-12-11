package top.mcfpp.intellij.lang;

import com.intellij.codeInspection.LocalInspectionTool;
import com.intellij.codeInspection.ProblemHighlightType;
import com.intellij.codeInspection.ProblemsHolder;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.DumbService;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiElementVisitor;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiReference;
import com.intellij.psi.search.searches.ReferencesSearch;
import com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.annotations.NotNull;

import java.util.Set;
import java.util.stream.Collectors;

public final class McfppUnusedDeclarationInspection extends LocalInspectionTool {
    @Override public @NotNull PsiElementVisitor buildVisitor(@NotNull ProblemsHolder holder, boolean onTheFly) {
        return new PsiElementVisitor() {
            @Override public void visitFile(@NotNull PsiFile file) {
                if (!(file instanceof McfppFile) || DumbService.isDumb(file.getProject())) return;
                Set<Integer> annotatedEntries = McfppAnnotations.in(file).syntax().uses().stream()
                        .map(use -> use.manualFunctionOffset())
                        .filter(offset -> offset >= 0)
                        .collect(Collectors.toSet());
                for (var symbol : McfppFileModels.get(file).symbols()) {
                    ProgressManager.checkCanceled();
                    boolean local = symbol.kind() == McfppSymbolKind.VARIABLE;
                    boolean function = symbol.kind() == McfppSymbolKind.FUNCTION && symbol.isTopLevel()
                            && symbol.bodyStart() >= 0 && !annotatedEntries.contains(symbol.nameOffset());
                    if ((!local && !function) || symbol.name().equals("_")) continue;
                    if (!(McfppSymbolResolver.elementFor(file, symbol) instanceof McfppNamedElement declared)) continue;
                    var identifier = declared.getNameIdentifier();
                    if (identifier == null) continue;
                    boolean hasUsage = !ReferencesSearch.search(declared)
                            .forEach(reference -> !isUsage(reference, file, symbol, local));
                    if (!hasUsage) {
                        holder.registerProblem(identifier, "Unused " + symbol.kind().presentableName(),
                                ProblemHighlightType.LIKE_UNUSED_SYMBOL);
                    }
                }
            }
        };
    }

    private static boolean isUsage(PsiReference reference, PsiFile source, McfppSymbol symbol, boolean local) {
        PsiElement element = reference.getElement();
        PsiFile file = element.getContainingFile();
        int offset = element.getTextRange().getStartOffset() + reference.getRangeInElement().getStartOffset();
        if (!(file instanceof McfppFile)) return true;
        var version = McfppFileModels.versionAnalysis(file);
        if (version.inactiveRanges().stream().anyMatch(range -> range.start() <= offset && offset < range.end())) {
            return false;
        }
        if (file.equals(source) && symbol.contains(offset)) return false;
        // A cross-file import may be the only indexed occurrence of a function's original name.
        if (!local) return true;
        var next = PsiTreeUtil.nextVisibleLeaf(element);
        return next == null || !next.textMatches("=");
    }
}
