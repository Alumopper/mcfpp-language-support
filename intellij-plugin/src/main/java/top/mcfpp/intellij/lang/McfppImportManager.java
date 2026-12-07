package top.mcfpp.intellij.lang;

import com.intellij.openapi.editor.Document;
import com.intellij.psi.PsiElement;
import org.jetbrains.annotations.Nullable;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

final class McfppImportManager {
    private McfppImportManager() {}

    static List<ImportCandidate> candidates(McfppFile file, String name) {
        McfppFileModel current = McfppFileModels.get(file);
        Set<ImportCandidate> candidates = new LinkedHashSet<>();
        for (PsiElement element : McfppSymbolResolver.findProjectSymbols(file.getProject(), name, true)) {
            if (!(element.getContainingFile() instanceof McfppFile candidateFile)) continue;
            McfppSymbol symbol = McfppFileModels.get(candidateFile).declarationAt(element.getTextOffset());
            if (symbol == null || !symbol.isTopLevel() || symbol.namespace().isEmpty() ||
                    McfppStandardLibrary.isImplicitNamespace(symbol.namespace()) ||
                    symbol.namespace().equals(current.namespace()) ||
                    current.importExposes(symbol.namespace(), symbol.name(), name)) continue;
            candidates.add(new ImportCandidate(symbol.namespace(), symbol.name()));
        }
        return candidates.stream().sorted(Comparator.comparing(ImportCandidate::qualifiedName)).toList();
    }

    static @Nullable ImportCandidate uniqueCandidate(McfppFile file, String name) {
        List<ImportCandidate> candidates = candidates(file, name);
        return candidates.size() == 1 ? candidates.getFirst() : null;
    }

    static String exposedName(McfppFileModel model, McfppSymbol symbol) {
        for (McfppImport imported : model.imports()) {
            if (imported.namespace().equals(symbol.namespace()) && imported.importedName().equals(symbol.name()) &&
                    imported.alias() != null) return imported.alias();
        }
        return symbol.name();
    }

    static String referenceText(McfppFile file, ImportCandidate candidate, int offset) {
        McfppFileModel model = McfppFileModels.get(file);
        boolean conflict = conflicts(file, model, candidate, candidate.name(), offset);
        for (McfppImport imported : model.imports()) {
            if (!imported.namespace().equals(candidate.namespace())) continue;
            if (imported.importedName().equals(candidate.name()) && imported.alias() != null &&
                    !conflicts(file, model, candidate, imported.alias(), offset)) return McfppNames.spelling(imported.alias());
            if (conflict && imported.isWildcard() && imported.alias() != null &&
                    model.visibleLocalSymbols(imported.alias(), offset).isEmpty()) {
                return McfppNames.spelling(imported.alias()) + ':' + McfppNames.spelling(candidate.name());
            }
        }
        return !candidate.namespace().isEmpty() && conflict
                ? candidate.qualifiedName() : McfppNames.spelling(candidate.name());
    }

    private static boolean conflicts(McfppFile file, McfppFileModel model, ImportCandidate candidate, String name, int offset) {
        if (model.visibleLocalSymbols(name, offset).stream().anyMatch(symbol ->
                symbol.kind() != McfppSymbolKind.FIELD || symbol.owner() != null ||
                        !symbol.namespace().equals(candidate.namespace()) || !symbol.name().equals(candidate.name()))) return true;
        for (McfppSymbol symbol : model.projectSymbols()) {
            if (symbol.name().equals(name) && (!symbol.namespace().equals(candidate.namespace()) ||
                    !symbol.name().equals(candidate.name()) || symbol.owner() != null)) return true;
        }
        if (!com.intellij.openapi.project.DumbService.isDumb(file.getProject())) {
            for (PsiElement target : McfppSymbolResolver.findProjectSymbols(file.getProject(), name, true)) {
                McfppSymbol symbol = McfppFileModels.get(target.getContainingFile()).declarationAt(target.getTextOffset());
                if (symbol == null || !symbol.isTopLevel() || symbol.namespace().equals(candidate.namespace())) continue;
                if (symbol.namespace().equals(model.namespace()) || McfppStandardLibrary.isImplicitNamespace(symbol.namespace()) ||
                        model.importExposes(symbol.namespace(), symbol.name(), name)) return true;
            }
        }
        for (McfppImport imported : model.imports()) {
            if (!imported.isWildcard() && imported.exposes(name) && (!imported.namespace().equals(candidate.namespace()) ||
                    !imported.originalName(name).equals(candidate.name()))) return true;
        }
        return false;
    }

    static int insertImport(Document document, String namespace, String name) {
        String source = document.getText();
        // Only unconditional header imports make a new global import redundant.
        int offset = McfppImportLayout.insertionOffset(source);
        var entries = McfppImportLayout.entries(source).stream().filter(entry -> entry.end() <= offset).toList();
        for (McfppImportLayout.Entry entry : entries) {
            McfppImport value = entry.value();
            if (value.namespace().equals(namespace) && value.alias() == null &&
                    (value.importedName().equals(name) || value.isWildcard())) return -1;
        }
        int insertion = offset;
        int following = offset;
        String target = new ImportCandidate(namespace, name).qualifiedName();
        for (McfppImportLayout.Entry entry : entries.reversed()) {
            int start = source.lastIndexOf('\n', entry.start() - 1) + 1;
            int priorStart = source.lastIndexOf('\n', start - 2) + 1;
            String prior = source.substring(priorStart, start).strip();
            if (!source.substring(start, entry.start()).isBlank() || !source.substring(entry.end(), following).isBlank() ||
                    prior.startsWith("//") || prior.endsWith("*/")) break;
            var value = entry.value();
            if ((value.namespace() + ':' + value.importedName()).compareTo(target) > 0) insertion = start;
            following = start;
        }
        String newline = source.contains("\r\n") ? "\r\n" : "\n";
        String prefix = insertion > 0 && source.charAt(insertion - 1) != '\n' ? newline : "";
        document.insertString(insertion, prefix + "import " + target + newline);
        return insertion;
    }

    record ImportCandidate(String namespace, String name) {
        String qualifiedName() { return namespace + ':' + McfppNames.spelling(name); }
    }
}
