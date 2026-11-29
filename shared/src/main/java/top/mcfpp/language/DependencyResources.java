package top.mcfpp.language;

import top.mcfpp.api.resources.PackResources;
import top.mcfpp.api.resources.VanillaPacks;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** Source locations for the effective resources declared by an editor project. */
public final class DependencyResources {
    private DependencyResources() {}

    public record Target(PackResources.Key key, Path file, int offset, boolean bundle) {}

    public static List<Target> scan(List<VanillaPacks.Dependency> dependencies, String version, Path projectRoot,
                                    Consumer<Exception> diagnostics) {
        var targets = new ArrayList<Target>();
        Path cache = projectRoot.resolve(".mcfpp/pack-sources");
        for (var dependency : dependencies) {
            try {
                var pack = VanillaPacks.open(dependency, version);
                boolean assets = dependency.kind().assets();
                for (var entry : pack.navigationFiles(cache).entrySet()) {
                    String relative = entry.getKey();
                    Path file = entry.getValue();
                    var key = PackResources.definition(relative, assets);
                    if (key != null) targets.add(new Target(key, file, 0, dependency.bundle()));
                    if (VanillaPacks.soundCatalog(relative, assets)) {
                        PackResources.sounds(relative.substring(0, relative.indexOf('/')), Files.readString(file))
                                .forEach((sound, offset) -> targets.add(new Target(sound, file, offset, dependency.bundle())));
                    }
                }
            } catch (IOException | IllegalArgumentException failure) {
                diagnostics.accept(failure);
            }
        }
        return List.copyOf(targets);
    }
}
