package top.mcfpp.intellij.shader;

import com.intellij.codeInsight.completion.*;
import com.intellij.codeInsight.lookup.LookupElementBuilder;
import org.jetbrains.annotations.NotNull;

public final class ShaderCompletion extends CompletionContributor {
    @Override public void fillCompletionVariants(@NotNull CompletionParameters params, @NotNull CompletionResultSet result) {
        var file = params.getOriginalFile();
        String text = params.getEditor().getDocument().getText();
        var input = IdeaShaderEditor.input(file, text);
        if (input == null) return;
        var shader = IdeaShaderEditor.get(file.getProject()).open(input);
        if (shader == null) return;
        int caret = params.getOffset();
        for (var proposal : shader.completion(caret, IdeaShaderEditor.locale())) {
            var item = proposal.documentation().isEmpty() ? LookupElementBuilder.create(proposal.label()) :
                    LookupElementBuilder.create(new ShaderDocumentation.Entry(file, proposal.documentation()), proposal.label());
            result.withPrefixMatcher(text.substring(proposal.start(), caret)).addElement(item.withTypeText(proposal.detail(), true)
                    .withInsertHandler((context, unused) -> {
                        var document = context.getDocument();
                        int end = Math.min(context.getTailOffset() + proposal.end() - caret, document.getTextLength());
                        document.replaceString(proposal.start(), end, proposal.insert());
                        int tail = proposal.start() + proposal.insert().length();
                        context.getEditor().getCaretModel().moveToOffset(tail);
                        context.setTailOffset(tail);
                    }));
        }
    }
}
