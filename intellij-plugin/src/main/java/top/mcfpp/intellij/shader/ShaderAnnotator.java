package top.mcfpp.intellij.shader;

import com.intellij.codeInspection.ProblemHighlightType;
import com.intellij.lang.annotation.*;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiFile;
import org.jetbrains.annotations.NotNull;
import top.mcfpp.language.shader.GlslParser;

import java.util.List;

public final class ShaderAnnotator extends ExternalAnnotator<ShaderAnnotator.Work, List<GlslParser.Problem>> {
    record Work(IdeaShaderEditor editor, IdeaShaderEditor.Input input) {}

    @Override public Work collectInformation(@NotNull PsiFile file) {
        var input = IdeaShaderEditor.input(file, file.getText());
        return input == null ? null : new Work(IdeaShaderEditor.get(file.getProject()), input);
    }

    @Override public List<GlslParser.Problem> doAnnotate(Work work) {
        var shader = work.editor.open(work.input);
        return shader == null ? List.of() : shader.diagnostics();
    }

    @Override public void apply(@NotNull PsiFile file, List<GlslParser.Problem> problems, @NotNull AnnotationHolder holder) {
        for (var problem : problems) {
            if (problem.start() < 0 || problem.end() > file.getTextLength() || problem.start() >= problem.end()) continue;
            var annotation = holder.newAnnotation(HighlightSeverity.ERROR, problem.message())
                    .range(new TextRange(problem.start(), problem.end()));
            if (problem.unresolvedName()) annotation.highlightType(ProblemHighlightType.LIKE_UNKNOWN_SYMBOL);
            annotation.create();
        }
    }
}
