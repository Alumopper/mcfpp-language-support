package top.mcfpp.language;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.zip.ZipFile;

/** Load the selected compiler's metadata without holding its JAR open between reads. */
public final class CompilerEditorResources {
    private CompilerEditorResources() {}

    public static InputStream open(String resource) {
        String compiler = System.getProperty("mcfpp.stdlib.jar", "").trim();
        if (!compiler.isEmpty()) {
            try (var zip = new ZipFile(Path.of(compiler).toFile())) {
                var entry = zip.getEntry(resource);
                if (entry != null) {
                    try (var input = zip.getInputStream(entry)) {
                        return new ByteArrayInputStream(input.readAllBytes());
                    }
                }
            } catch (IOException | java.nio.file.InvalidPathException ignored) {
                // Standalone servers and older compiler distributions use the bundled metadata.
            }
        }
        return CompilerEditorResources.class.getClassLoader().getResourceAsStream(resource);
    }
}
