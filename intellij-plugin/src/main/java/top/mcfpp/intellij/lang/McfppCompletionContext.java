package top.mcfpp.intellij.lang;

import com.intellij.codeInsight.completion.CompletionParameters;
import com.intellij.codeInsight.completion.CompletionResultSet;
import com.intellij.openapi.editor.Document;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import top.mcfpp.language.TemplateParentSite;

record McfppCompletionContext(@NotNull Kind kind, @Nullable String qualifier, @Nullable TemplateParentSite parentSite) {
    enum Kind { GLOBAL, VALUE, TYPE, MEMBER, NAMESPACE, TEMPLATE_PARENT }

    private McfppCompletionContext(Kind kind, String qualifier) {
        this(kind, qualifier, null);
    }

    static @NotNull McfppCompletionContext create(
            @NotNull CompletionParameters parameters,
            @NotNull CompletionResultSet result,
            @NotNull McfppFileModel model
    ) {
        Document document = parameters.getEditor().getDocument();
        CharSequence source = document.getCharsSequence();
        int start = Math.max(0, parameters.getOffset() - result.getPrefixMatcher().getPrefix().length());
        String before = source.subSequence(0, start).toString();
        var parent = TemplateParentSite.at(source, parameters.getOffset());
        if (parent != null) {
            String namespace = parent.qualifier();
            if (namespace != null) for (McfppImport imported : model.imports()) {
                if (imported.isWildcard() && namespace.equals(imported.alias())) {
                    namespace = imported.namespace();
                    break;
                }
            }
            return new McfppCompletionContext(Kind.TEMPLATE_PARENT, namespace, parent);
        }
        if (top.mcfpp.language.CompletionScope.isCallableParameterType(before) ||
                top.mcfpp.language.CompletionScope.isTypeArgumentOrCast(before))
            return new McfppCompletionContext(Kind.TYPE, null);
        int separator = previousNonWhitespace(source, start - 1);
        if (separator < 0) return new McfppCompletionContext(Kind.GLOBAL, null);

        char value = source.charAt(separator);
        if (value != '.' && value != ':') return new McfppCompletionContext(
                top.mcfpp.language.CompletionScope.isValuePosition(before) ? Kind.VALUE : Kind.GLOBAL, null);
        if (value == ':' && McfppDeclarationSyntax.isAnnotationColon(source, separator)) {
            return new McfppCompletionContext(Kind.TYPE, null);
        }
        String qualifier = value == '.' ? McfppTypes.memberReceiver(parameters.getOriginalFile(), separator)
                : identifierBefore(source, separator - 1, true);
        if (qualifier == null || qualifier.isEmpty()) return new McfppCompletionContext(Kind.GLOBAL, null);
        if (value == ':') {
            for (McfppImport imported : model.imports()) {
                if (imported.isWildcard() && qualifier.equals(imported.alias())) {
                    return new McfppCompletionContext(Kind.NAMESPACE, imported.namespace());
                }
            }
            return new McfppCompletionContext(Kind.NAMESPACE, qualifier);
        }

        String inferred = McfppTemplateLiterals.expressionType(parameters.getOriginalFile(), qualifier, parameters.getOffset());
        String owner = inferred == null ? qualifier : inferred;
        for (McfppImport imported : model.imports()) {
            if (!imported.isWildcard() && owner.equals(imported.alias())) owner = imported.importedName();
        }
        return new McfppCompletionContext(Kind.MEMBER, owner);
    }

    boolean acceptsParent(McfppSymbol symbol) {
        if (parentSite == null) return true;
        if (symbol.kind() != McfppSymbolKind.TYPE || !symbol.isTopLevel() ||
                symbol.name().equals(parentSite.child()) && qualifier == null ||
                qualifier != null && !qualifier.equals(symbol.namespace())) return false;
        var header = McfppTokenScanner.lex(symbol.signature()).tokens();
        for (var token : header) {
            switch (token.text()) {
                case "final", "object" -> { return false; }
                case "entity" -> { return parentSite.entity(); }
                case "data" -> { return !parentSite.entity(); }
                default -> { }
            }
        }
        return false;
    }

    private static int previousNonWhitespace(CharSequence source, int offset) {
        while (offset >= 0 && Character.isWhitespace(source.charAt(offset))) offset--;
        return offset;
    }

    private static String identifierBefore(CharSequence source, int offset, boolean allowDots) {
        offset = previousNonWhitespace(source, offset);
        int end = offset + 1;
        while (offset >= 0) {
            char value = source.charAt(offset);
            if (!(Character.isUnicodeIdentifierPart(value) || value == '_' || value == '$' ||
                    allowDots && value == '.')) break;
            offset--;
        }
        if (offset >= 0 && source.charAt(offset) == '@') offset--;
        return source.subSequence(offset + 1, end).toString();
    }
}
