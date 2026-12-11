package top.mcfpp.intellij.project;

import com.intellij.openapi.roots.ProjectFileIndex;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.util.io.FileUtil;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess;
import com.intellij.testFramework.PsiTestUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import top.mcfpp.language.ProjectConfiguration;

import java.nio.file.Files;
import java.nio.file.Path;

public final class McfppNestedOutputIntegrationTest extends BasePlatformTestCase {
    public void testNestedOutputIsExcludedFromTheExistingModule() throws Exception {
        Path collection = Files.createTempDirectory("mcfpp-collection");
        Disposer.register(getTestRootDisposable(), () -> FileUtil.delete(collection.toFile()));
        VfsRootAccess.allowRootAccess(getTestRootDisposable(), collection.toString());
        Path pack = collection.resolve("pack");
        Path generated = Files.createDirectories(pack.resolve("generated/preview"));
        Path sources = Files.createDirectories(pack.resolve("src/main/mcfpp"));
        var fs = LocalFileSystem.getInstance();
        var contentRoot = fs.refreshAndFindFileByNioFile(collection);
        assertNotNull(contentRoot);
        PsiTestUtil.addContentRoot(getModule(), contentRoot);
        var outputDir = fs.refreshAndFindFileByNioFile(generated);
        var sourceDir = fs.refreshAndFindFileByNioFile(sources);
        assertNotNull(outputDir);
        assertNotNull(sourceDir);

        var config = ProjectConfiguration.parse(pack.resolve("mcfpp.toml"), """
                schema=1
                namespace="pack"
                targetPath="generated"
                """);
        var service = getProject().getService(McfppProjectService.class);
        var index = ProjectFileIndex.getInstance(getProject());
        assertTrue(index.isInContent(outputDir));
        service.excludeBuildOutput(config);
        assertTrue(index.isExcluded(outputDir));
        assertSame(getModule(), index.getModuleForFile(sourceDir));
    }
}
