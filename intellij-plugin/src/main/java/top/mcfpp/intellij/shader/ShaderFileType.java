package top.mcfpp.intellij.shader;

import com.intellij.lang.Language;
import com.intellij.openapi.fileTypes.*;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.util.io.ByteSequence;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.vfs.JarFileSystem;
import org.jetbrains.annotations.NotNull;
import top.mcfpp.language.shader.ShaderWorkspace;

import javax.swing.Icon;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

public final class ShaderFileType extends LanguageFileType {
    public static final Language LANGUAGE = new Language("MinecraftShader") {};
    public static final ShaderFileType INSTANCE = new ShaderFileType();

    private ShaderFileType() { super(LANGUAGE); }

    @Override public @NotNull String getName() { return "Minecraft Shader"; }
    @Override public @NotNull String getDescription() { return "Minecraft resource pack shader"; }
    @Override public @NotNull String getDefaultExtension() { return "glsl"; }
    @Override public Icon getIcon() { return null; }

    public static final class Detector implements FileTypeRegistry.FileTypeDetector {
        @Override public FileType detect(@NotNull VirtualFile file, @NotNull ByteSequence bytes, CharSequence text) {
            if (text == null || !hasShaderExtension(file.getExtension())) return null;
            if (file.getFileSystem() instanceof JarFileSystem) {
                String path = file.getPath();
                int archive = path.indexOf("!/");
                if (archive < 0) return null;
                String entry = path.substring(archive + 1);
                return entry.contains("/assets/") && entry.contains("/shaders/") ? INSTANCE : null;
            }
            if (!IdeaShaderEditor.isLocal(file)) return null;
            var path = file.toNioPath();
            if (ShaderWorkspace.recognizesSource(path, List.of())) return INSTANCE;
            var manager = ProjectManager.getInstanceIfCreated();
            if (manager == null) return null;
            var roots = Arrays.stream(manager.getOpenProjects()).map(Project::getBasePath)
                    .filter(Objects::nonNull).map(Path::of).toList();
            return ShaderWorkspace.recognizesSource(path, roots) ? INSTANCE : null;
        }

        private static boolean hasShaderExtension(String extension) {
            return "vsh".equals(extension) || "fsh".equals(extension) || "glsl".equals(extension);
        }
    }
}
