package top.mcfpp.intellij.shader;

import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess;
import com.intellij.testFramework.PsiTestUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

public final class ShaderEditorIntegrationTest extends BasePlatformTestCase {
    private Path pack;
    private static final String SOURCE = """
            #version 330
            #include <test:helper.glsl>
            void main() {
                gl_Position = vec4(helper() * clamp(1.0, 0.0, 1.0));
            }
            """;

    @Override protected void setUp() throws Exception {
        super.setUp();
        pack = Files.createTempDirectory("idea-mcfpp-shader");
        VfsRootAccess.allowRootAccess(getTestRootDisposable(), pack.toString());
        PsiTestUtil.addContentRoot(getModule(), LocalFileSystem.getInstance().refreshAndFindFileByNioFile(pack));
    }

    private VirtualFile put(String relative, String text) throws IOException {
        var file = pack.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
        return LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file);
    }

    public void testStandaloneSourceCompletionDocsNavigationAndDiagnostics() throws IOException {
        put("pack.mcmeta", "{\"pack\":{\"min_format\":[97,1],\"max_format\":[97,1]}}");
        var include = put("assets/test/shaders/include/helper.glsl", "float helper() { return 1.0; }");
        var shader = put("assets/test/shaders/core/demo.vsh", SOURCE);
        myFixture.configureFromExistingVirtualFile(shader);
        assertEquals(ShaderFileType.INSTANCE, myFixture.getFile().getFileType());

        var editor = myFixture.getEditor();
        var file = myFixture.getFile();
        int builtin = SOURCE.indexOf("clamp");
        var provider = new ShaderDocumentation();
        var entry = provider.getCustomDocumentationElement(editor, file, file.findElementAt(builtin), builtin);
        assertNotNull(entry);
        assertTrue(provider.generateDoc(entry, null).contains("registry.khronos.org"));
        int reference = SOURCE.indexOf("helper.glsl");
        var targets = new ShaderNavigation().getGotoDeclarationTargets(file.findElementAt(reference), reference, editor);
        assertNotNull(targets);
        assertEquals(include, targets[0].getContainingFile().getVirtualFile());

        int call = SOURCE.indexOf("helper()") + "helper".length() - 1;
        WriteCommandAction.runWriteCommandAction(getProject(), () -> editor.getDocument().deleteString(call, call + 1));
        editor.getCaretModel().moveToOffset(call);
        LookupElement[] items = myFixture.completeBasic();
        assertTrue(items == null ? editor.getDocument().getText().contains("helper() * clamp") :
                Arrays.stream(items).anyMatch(item -> item.getLookupString().equals("helper")));
        if (items != null) myFixture.finishLookup('\n');

        int semi = editor.getDocument().getText().indexOf(';');
        WriteCommandAction.runWriteCommandAction(getProject(), () -> editor.getDocument().deleteString(semi, semi + 1));
        assertTrue(myFixture.doHighlighting(HighlightSeverity.ERROR).stream()
                .anyMatch(problem -> "Expected ';'".equals(problem.getDescription())));
    }

    public void testPostEffectStageReference() throws IOException {
        put("pack.mcmeta", "{\"pack\":{\"pack_format\":64}}");
        String source = "{\"passes\":[{\"vertex_shader\":\"minecraft:post/blur\",\"fragment_shader\":\"minecraft:post/box_blur\",\"output\":\"minecraft:main\"}]}";
        var file = put("assets/test/post_effect/demo.json", source);
        myFixture.configureFromExistingVirtualFile(file);
        var reference = ShaderNavigation.information(myFixture.getFile(), source.indexOf("post/box_blur"));
        assertNotNull(reference);
        assertTrue(reference.markdown().contains("Minecraft 1.21.8"));
    }
}
