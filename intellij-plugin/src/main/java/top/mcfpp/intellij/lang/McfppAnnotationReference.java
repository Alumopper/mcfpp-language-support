package top.mcfpp.intellij.lang;

import com.intellij.openapi.util.TextRange;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.fileTypes.FileTypeManager;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.testFramework.LightVirtualFile;
import com.intellij.psi.JavaPsiFacade;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.psi.PsiReferenceBase;
import com.intellij.psi.search.GlobalSearchScope;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import top.mcfpp.intellij.mni.McfppLibraryRootsProvider;

import java.util.regex.Pattern;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;

/** Resolves the actual provider, including registrations whose public annotation name is an alias. */
final class McfppAnnotationReference extends PsiReferenceBase<PsiElement> {
    private static final Key<ConcurrentHashMap<String, PsiFile>> SOURCES = Key.create("mcfpp.annotation.source.files");
    McfppAnnotationReference(@NotNull PsiElement element) {
        super(element, TextRange.create(1, element.getTextLength()), true);
    }

    @Override
    public @Nullable PsiElement resolve() {
        var analysis = McfppAnnotations.in(myElement.getContainingFile());
        var use = analysis.syntax().nameAt(myElement.getTextOffset());
        if (use == null) return null;
        var descriptor = top.mcfpp.language.AnnotationCatalog.resolve(analysis.visible(), use.name(), use.target());
        if (descriptor == null) return null;
        var project = myElement.getProject();
        if (descriptor.sourceFile() != null) {
            if (descriptor.sourceLine() != null) {
                PsiFile fallback = null;
                for (VirtualFile root : McfppLibraryRootsProvider.compilerSourceRoots(project)) {
                    var file = sourceFile(root.findFileByRelativePath(descriptor.sourceFile()));
                    var target = declaration(file, descriptor.sourceMember());
                    if (target != null) return target;
                    if (fallback == null) fallback = file;
                }
                var builtinRoot = McfppLibraryRootsProvider.bundledCompilerSourcesRoot();
                if (builtinRoot != null) {
                    var file = sourceFile(builtinRoot.findFileByRelativePath(descriptor.sourceFile()));
                    var target = declaration(file, descriptor.sourceMember());
                    if (target != null) return target;
                    if (fallback == null) fallback = file;
                }
                if (fallback != null) return fallback;
                var bundled = bundledSource(descriptor.sourceFile());
                if (bundled != null) {
                    var target = declaration(bundled, descriptor.sourceMember());
                    return target == null ? bundled : target;
                }
            } else {
                var config = McfppNamespaceResolver.infer(myElement.getContainingFile()).dependency();
                if (config != null) {
                    for (String directory : java.util.List.of("src/main/kotlin", "src/main/java", "src/test/kotlin", "src/test/java")) {
                        var file = config.getParent().findFileByRelativePath(directory + "/" + descriptor.sourceFile());
                        var target = declaration(sourceFile(file), descriptor.sourceMember());
                        if (target != null) return target;
                    }
                }
            }
        }
        if (descriptor.provider() != null && !DumbService.isDumb(project)) {
            var provider = JavaPsiFacade.getInstance(project).findClass(descriptor.provider().replace('$', '.'),
                    GlobalSearchScope.allScope(project));
            if (provider != null) return provider.getNavigationElement();
        }
        return null;
    }

    private @Nullable PsiFile sourceFile(@Nullable VirtualFile source) {
        return source == null ? null : PsiManager.getInstance(myElement.getProject()).findFile(source);
    }

    private @Nullable PsiFile bundledSource(String path) {
        var project = myElement.getProject();
        var sources = project.getUserData(SOURCES);
        if (sources == null) {
            sources = new ConcurrentHashMap<>();
            project.putUserData(SOURCES, sources);
        }
        return sources.computeIfAbsent(path, name -> {
            try (var input = McfppAnnotationReference.class.getResourceAsStream("/compiler-sources/" + name)) {
                if (input == null) return null;
                String fileName = name.substring(name.lastIndexOf('/') + 1);
                var fileType = FileTypeManager.getInstance().getFileTypeByFileName(fileName);
                var file = new LightVirtualFile(fileName, fileType, new String(input.readAllBytes(), StandardCharsets.UTF_8));
                file.setWritable(false);
                return PsiManager.getInstance(project).findFile(file);
            } catch (IOException ignored) {
                return null;
            }
        });
    }

    private @Nullable PsiElement declaration(@Nullable PsiFile file, String name) {
        if (file == null || name == null) return null;
        var declaration = Pattern.compile("\\b(?:class|interface|object|fun|val)\\s+(" + Pattern.quote(name) + ")\\b").matcher(file.getText());
        return declaration.find() ? file.findElementAt(declaration.start(1)) : null; // annotation class Name
    }
}
