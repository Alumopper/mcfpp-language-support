package top.mcfpp.intellij.shader;

import com.intellij.DynamicBundle;
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.editor.EditorFactory;
import com.intellij.openapi.editor.event.DocumentEvent;
import com.intellij.openapi.editor.event.DocumentListener;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ProjectRootManager;
import com.intellij.openapi.vfs.*;
import com.intellij.openapi.vfs.newvfs.BulkFileListener;
import com.intellij.openapi.vfs.newvfs.events.VFileEvent;
import com.intellij.psi.PsiFile;
import org.jetbrains.annotations.NotNull;
import top.mcfpp.intellij.tooling.McfppSettings;
import top.mcfpp.language.shader.ShaderEditor;
import top.mcfpp.language.shader.ShaderWorkspace;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

@Service(Service.Level.PROJECT)
public final class IdeaShaderEditor implements Disposable {
    record Input(Path file, String text, Map<Path, String> overlays, List<Path> roots, Path client) {}
    private final ShaderEditor editor = new ShaderEditor();
    private final AtomicBoolean restartQueued = new AtomicBoolean();
    private final Project project;

    public IdeaShaderEditor(Project project) {
        this.project = project;
        project.getMessageBus().connect(this).subscribe(VirtualFileManager.VFS_CHANGES, new BulkFileListener() {
            @Override public void after(@NotNull List<? extends VFileEvent> events) {
                if (events.stream().noneMatch(event -> relevant(event.getPath()) || event.getFile() != null && event.getFile().isDirectory())) return;
                editor.invalidate();
                restart();
            }
        });
        EditorFactory.getInstance().getEventMulticaster().addDocumentListener(new DocumentListener() {
            @Override public void documentChanged(@NotNull DocumentEvent event) {
                var file = FileDocumentManager.getInstance().getFile(event.getDocument());
                if (file != null && relevant(file.getPath())) restart();
            }
        }, this);
    }

    private static boolean relevant(String path) {
        return path.endsWith(".glsl") || path.endsWith(".vsh") || path.endsWith(".fsh") || path.contains("/post_effect/")
                || path.endsWith("/mcfpp.toml") || path.endsWith("/mcfpp.json") || path.endsWith("/pack.mcmeta")
                || path.endsWith(".zip") || path.endsWith(".jar") || path.endsWith(".png");
    }

    private void restart() {
        if (!restartQueued.compareAndSet(false, true)) return;
        ApplicationManager.getApplication().invokeLater(() -> {
            restartQueued.set(false);
            if (!project.isDisposed()) DaemonCodeAnalyzer.getInstance(project).restart();
        });
    }

    static String locale() { return DynamicBundle.getLocale().toLanguageTag(); }

    static IdeaShaderEditor get(Project project) { return project.getService(IdeaShaderEditor.class); }

    static Input input(PsiFile file, String text) {
        var virtual = file.getVirtualFile();
        if (virtual == null || !isLocal(virtual)) return null;
        Path path = virtual.toNioPath();
        if (path == null || !ShaderWorkspace.candidate(path)) return null;
        var manager = FileDocumentManager.getInstance();
        var overlays = new HashMap<Path, String>();
        for (var document : manager.getUnsavedDocuments()) {
            var other = manager.getFile(document);
            if (other == null || !isLocal(other) || !relevant(other.getPath())) continue;
            Path changed = other.toNioPath();
            if (changed != null) overlays.put(changed, document.getText());
        }
        var project = file.getProject();
        var roots = new LinkedHashSet<Path>();
        if (project.getBasePath() != null) roots.add(Path.of(project.getBasePath()));
        for (var root : ProjectRootManager.getInstance(project).getContentRoots()) {
            if (isLocal(root)) roots.add(root.toNioPath());
        }
        Path client = null;
        String setting = McfppSettings.get(project).minecraftAssetsPath;
        if (!setting.isBlank()) {
            try {
                client = Path.of(setting);
                if (!client.isAbsolute() && !roots.isEmpty()) client = roots.getFirst().resolve(client);
            } catch (InvalidPathException ignored) {
                // The toolchain settings validate the selected path.
            }
        }
        return new Input(path, text, Map.copyOf(overlays), List.copyOf(roots), client);
    }

    static boolean isLocal(VirtualFile file) {
        return StandardFileSystems.FILE_PROTOCOL.equals(file.getFileSystem().getProtocol());
    }

    ShaderEditor.Document open(Input input) {
        if (input == null) return null;
        return editor.open(input.file, input.text, input.overlays, input.roots, input.client);
    }

    @Override public void dispose() { editor.invalidate(); }
}
