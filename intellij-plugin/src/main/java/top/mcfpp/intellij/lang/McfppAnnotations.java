package top.mcfpp.intellij.lang;

import com.intellij.openapi.vfs.VfsUtilCore;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.vfs.VirtualFileManager;
import com.intellij.psi.PsiFile;
import com.intellij.psi.util.CachedValueProvider;
import com.intellij.psi.util.CachedValuesManager;
import top.mcfpp.language.AnnotationCatalog;
import top.mcfpp.language.AnnotationCatalog.Entry;
import top.mcfpp.language.AnnotationEditorSites;
import top.mcfpp.language.AnnotationSyntax;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class McfppAnnotations {
    record Analysis(AnnotationSyntax.Document syntax, Map<String, Entry> visible) {
        Entry entry(String name, java.util.Set<AnnotationCatalog.Target> targets) {
            return AnnotationCatalog.forTarget(visible, targets).get(name);
        }
    }

    private McfppAnnotations() {}

    public static boolean isManualEntry(PsiFile file, int nameOffset) {
        if (com.intellij.openapi.util.text.StringUtil.indexOf(file.getViewProvider().getContents(), "Run") < 0) return false;
        var analysis = in(file);
        var uses = analysis.syntax().uses().stream().filter(use -> use.manualFunctionOffset() == nameOffset &&
                AnnotationSyntax.isManualRun(AnnotationCatalog.resolve(analysis.visible(), use.name(), use.target()))).toList();
        return uses.size() == 1 && uses.getFirst().arguments().isEmpty();
    }

    static Analysis in(PsiFile file) {
        return CachedValuesManager.getCachedValue(file, () -> {
            var inference = McfppNamespaceResolver.infer(file);
            var syntax = AnnotationSyntax.parse(McfppFileModels.activeSource(file));
            String namespace = syntax.namespace() == null ? inference.namespace() : syntax.namespace();
            var dependencies = new ArrayList<Object>(List.of(file, VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS));
            if (inference.dependency() != null) dependencies.add(inference.dependency());
            var project = new ArrayList<Entry>();
            VirtualFile directory = inference.dependency() == null ? null : inference.dependency().getParent();
            VirtualFile generated = directory == null ? null : directory.findChild(".mcfpp");
            if (generated != null) {
                read(generated.findChild("annotations.json"), false, project, dependencies);
                read(generated.findChild("ide-model.json"), true, project, dependencies);
            }
            boolean testSource = file.getVirtualFile() != null && file.getVirtualFile().getPath().contains("/src/test/mcfpp/");
            var analysis = new Analysis(syntax, AnnotationCatalog.visible(namespace, syntax.imports(), project, testSource));
            return CachedValueProvider.Result.create(analysis, dependencies.toArray());
        });
    }

    private static void read(VirtualFile file, boolean projectModel, List<Entry> entries, List<Object> dependencies) {
        if (file == null) return;
        dependencies.add(file);
        try (var source = new StringReader(VfsUtilCore.loadText(file))) {
            entries.addAll(projectModel ? AnnotationCatalog.readProjectModel(source) : AnnotationCatalog.read(source));
        } catch (IOException | com.google.gson.JsonParseException ignored) {
            // A project sync may replace the metadata between VFS observations.
        }
    }

    static List<McfppCallableInfo> signatures(PsiFile file, AnnotationEditorSites.Arguments site) {
        if (site == null) return List.of();
        var entry = in(file).entry(site.name(), site.targets());
        return entry == null || entry.signatures() == null ? List.of() : entry.signatures().stream()
                .map(signature -> McfppCallableInfo.fromSignature(entry.signature(site.name(), signature))).toList();
    }
}
