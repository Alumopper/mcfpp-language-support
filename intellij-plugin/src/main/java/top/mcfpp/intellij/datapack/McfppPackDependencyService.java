package top.mcfpp.intellij.datapack;

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.SimpleModificationTracker;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.vfs.VirtualFileManager;
import com.intellij.openapi.vfs.newvfs.BulkFileListener;
import com.intellij.openapi.vfs.newvfs.events.VFileEvent;
import org.jetbrains.annotations.NotNull;
import top.mcfpp.language.DependencyResources;
import top.mcfpp.language.ProjectConfiguration;

import java.nio.file.InvalidPathException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Service(Service.Level.PROJECT)
public final class McfppPackDependencyService extends SimpleModificationTracker implements Disposable {
    private static final Logger LOG = Logger.getInstance(McfppPackDependencyService.class);
    record Entry(DependencyResources.Target target, VirtualFile file) {}
    private record Snapshot(ProjectConfiguration config, List<Entry> entries, Object generation) {}

    private final Project project;
    private final ConcurrentHashMap<Path, Snapshot> snapshots = new ConcurrentHashMap<>();
    private final HashMap<Path, Set<LocalFileSystem.WatchRequest>> watches = new HashMap<>();

    public McfppPackDependencyService(Project project) {
        this.project = project;
        project.getMessageBus().connect(this).subscribe(VirtualFileManager.VFS_CHANGES, new BulkFileListener() {
            @Override public void after(@NotNull List<? extends VFileEvent> events) {
                for (var entry : snapshots.entrySet()) {
                    var snapshot = entry.getValue();
                    if (events.stream().noneMatch(event -> affects(snapshot.config, event.getPath()))) continue;
                    if (snapshots.remove(entry.getKey(), snapshot)) {
                        incModificationCount();
                        if (events.stream().noneMatch(event -> event.getPath().endsWith("/mcfpp.toml") ||
                                event.getPath().endsWith("/mcfpp.json"))) entries(snapshot.config);
                    }
                }
            }
        });
    }

    List<Entry> entries(ProjectConfiguration configuration) {
        if (configuration.packs().isEmpty()) return List.of();
        var pending = new Snapshot(configuration, List.of(), new Object());
        var entry = snapshots.compute(configuration.file(), (file, old) ->
                old != null && old.config.equals(configuration) ? old : pending);
        if (entry == pending) ApplicationManager.getApplication().executeOnPooledThread(() -> load(pending));
        return entry.entries;
    }

    private void load(Snapshot pending) {
        var config = pending.config;
        var fs = LocalFileSystem.getInstance();
        var dirs = config.packs().stream().map(pack -> pack.path()).filter(Files::isDirectory).map(Path::toString).toList();
        var archives = config.packs().stream().map(pack -> pack.path()).filter(path -> !Files.isDirectory(path))
                .map(Path::getParent).filter(java.util.Objects::nonNull).map(Path::toString).distinct().toList();
        synchronized (watches) {
            if (project.isDisposed() || snapshots.get(config.file()) != pending) return;
            watches.put(config.file(), fs.replaceWatchedRoots(watches.getOrDefault(config.file(), Set.of()), dirs, archives));
        }
        var targets = DependencyResources.scan(config.packs(), config.version(), config.root(),
                error -> LOG.warn(error.getMessage()));
        var entries = targets.stream().map(target -> new Entry(target, fs.refreshAndFindFileByNioFile(target.file())))
                .filter(entry -> entry.file != null).toList();
        if (project.isDisposed() || !snapshots.replace(config.file(), pending, new Snapshot(config, entries, pending.generation))) return;
        incModificationCount();
        ApplicationManager.getApplication().invokeLater(() -> {
            if (!project.isDisposed()) DaemonCodeAnalyzer.getInstance(project).restart();
        });
    }

    private static boolean affects(ProjectConfiguration config, String path) {
        try {
            Path changed = Path.of(path).toAbsolutePath().normalize();
            return changed.equals(config.file()) || config.packs().stream().anyMatch(pack -> changed.startsWith(pack.path()));
        } catch (InvalidPathException ignored) {
            return false;
        }
    }

    public boolean watches(String path) {
        return snapshots.values().stream().anyMatch(snapshot -> affects(snapshot.config, path));
    }

    @Override public void dispose() {
        snapshots.clear();
        synchronized (watches) {
            watches.values().forEach(LocalFileSystem.getInstance()::removeWatchedRoots);
            watches.clear();
        }
    }
}
