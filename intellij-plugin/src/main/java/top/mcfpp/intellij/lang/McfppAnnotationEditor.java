package top.mcfpp.intellij.lang;

import com.intellij.codeInsight.AutoPopupController;
import com.intellij.codeInsight.completion.CompletionResultSet;
import com.intellij.codeInsight.completion.InsertionContext;
import com.intellij.codeInsight.editorActions.TypedHandlerDelegate;
import com.intellij.codeInsight.lookup.LookupElementBuilder;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.Project;
import com.intellij.lang.annotation.AnnotationHolder;
import com.intellij.lang.annotation.Annotator;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import org.jetbrains.annotations.NotNull;
import top.mcfpp.intellij.datapack.PackResourceIndex;
import top.mcfpp.language.AnnotationCatalog;
import top.mcfpp.language.AnnotationEditorSites;
import top.mcfpp.language.AnnotationSyntax;

public final class McfppAnnotationEditor extends TypedHandlerDelegate implements Annotator {

    static boolean complete(PsiFile file, int offset, CompletionResultSet result) {
        String source = McfppFileModels.activeSource(file);
        var name = AnnotationEditorSites.nameAt(source, offset);
        if (name != null) {
            var scoped = result.withPrefixMatcher(source.substring(name.start(), offset));
            var analysis = McfppAnnotations.in(file);
            var use = analysis.syntax().nameAt(name.start());
            var targets = use == null || use.target() == null ? name.targets() : java.util.Set.of(use.target());
            AnnotationCatalog.forTarget(analysis.visible(), targets).forEach((spelling, descriptor) -> {
                var signatures = descriptor.signatures();
                var required = signatures == null || signatures.isEmpty() ? java.util.List.<AnnotationCatalog.Parameter>of() : signatures.getFirst();
                String signature = signatures == null ? "(…)" : descriptor.signature(spelling, required).substring(spelling.length() + 1);
                var first = required.isEmpty() ? null : required.getFirst();
                scoped.addElement(LookupElementBuilder.create("@" + spelling)
                            .withTailText(signature, true)
                            .withTypeText("Annotation", true)
                            .withInsertHandler((context, item) -> {
                                removeSuffix(context, source.substring(offset, name.end()));
                                if (name.hasArguments() || first == null) return;
                                int tail = context.getTailOffset();
                                boolean string = first.type().equals("string");
                                String suffix = required.stream().map(parameter -> parameter.type().equals("string") ? "\"\"" : "")
                                        .collect(java.util.stream.Collectors.joining(", ", "(", ")")) +
                                        (name.targets().contains(AnnotationCatalog.Target.PARAMETER) &&
                                                (name.end() == source.length() || !Character.isWhitespace(source.charAt(name.end()))) ? " " : "");
                                context.getDocument().insertString(tail, suffix);
                                context.setTailOffset(tail + suffix.length());
                                context.getEditor().getCaretModel().moveToOffset(tail + (string ? 2 : 1));
                    }));
            });
            result.stopHere();
            return true;
        }
        var args = AnnotationEditorSites.argumentsAt(source, offset);
        if (!hasResourceArgument(file, args)) return false;
        var kind = AnnotationEditorSites.kindAt(source, offset, args);
        if (kind == null) return false;
        var scoped = result.withPrefixMatcher(source.substring(kind.start(), offset));
        String suffix = source.substring(offset, kind.end());
        for (String value : PackResourceIndex.annotationKinds(file)) {
            scoped.addElement(LookupElementBuilder.create(value).withTypeText("Resource kind", true)
                    .withInsertHandler((context, item) -> {
                        removeSuffix(context, suffix);
                        if (kind.quoted()) return;
                        int start = context.getStartOffset();
                        context.getDocument().replaceString(start, context.getTailOffset(), '"' + value + '"');
                        context.setTailOffset(start + value.length() + 2);
                        context.getEditor().getCaretModel().moveToOffset(context.getTailOffset());
                    }));
        }
        result.stopHere();
        return true;
    }

    private static boolean hasResourceArgument(PsiFile file, AnnotationEditorSites.Arguments args) {
        if (args == null) return false;
        var descriptor = McfppAnnotations.in(file).entry(args.name(), args.targets());
        return descriptor != null && descriptor.signatures() != null && descriptor.signatures().stream().anyMatch(parameters ->
                args.index() < parameters.size() && "resourceKind".equals(parameters.get(args.index()).values()));
    }

    private static void removeSuffix(InsertionContext context, String suffix) {
        int tail = context.getTailOffset();
        var text = context.getDocument().getCharsSequence();
        if (!suffix.isEmpty() && tail + suffix.length() <= text.length() &&
                suffix.contentEquals(text.subSequence(tail, tail + suffix.length()))) {
            context.getDocument().deleteString(tail, tail + suffix.length());
        }
    }

    static AnnotationEditorSites.Arguments argumentsAt(PsiFile file, int offset) {
        return file instanceof McfppFile ? AnnotationEditorSites.argumentsAt(McfppFileModels.activeSource(file), offset) : null;
    }

    @Override public void annotate(@NotNull PsiElement element, @NotNull AnnotationHolder holder) {
        if (!(element instanceof McfppFile file) || McfppLspState.isRunning(file.getProject())) return;
        var analysis = McfppAnnotations.in(file);
        for (var issue : AnnotationSyntax.issues(analysis.syntax(), analysis.visible(), true)) {
            if (issue.end() <= issue.start() || issue.end() > file.getTextLength()) continue;
            var annotation = holder.newAnnotation(HighlightSeverity.ERROR, issue.message())
                    .range(new TextRange(issue.start(), issue.end()));
            if (issue.unresolvedName()) {
                annotation = annotation.highlightType(com.intellij.codeInspection.ProblemHighlightType.LIKE_UNKNOWN_SYMBOL);
            }
            annotation.create();
        }
    }

    @Override
    public @NotNull Result checkAutoPopup(char typed, @NotNull Project project, @NotNull Editor editor, @NotNull PsiFile file) {
        if (!(file instanceof McfppFile) || typed != '@' && typed != '"' && typed != '\'' ||
                McfppLspState.isRunning(project)) return Result.CONTINUE;
        int offset = editor.getCaretModel().getOffset();
        String source = editor.getDocument().getText();
        String proposed = source.substring(0, offset) + typed + source.substring(offset);
        if (typed == '@') {
            if (AnnotationEditorSites.nameAt(proposed, offset + 1) == null) return Result.CONTINUE;
        } else {
            var args = AnnotationEditorSites.argumentsAt(proposed, offset + 1);
            if (!hasResourceArgument(file, args) || AnnotationEditorSites.kindAt(proposed, offset + 1, args) == null)
                return Result.CONTINUE;
        }
        AutoPopupController.getInstance(project).scheduleAutoPopup(editor);
        return Result.STOP;
    }
}
