package top.mcfpp.intellij.datapack;

import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.psi.*;
import com.intellij.psi.search.searches.ReferencesSearch;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.testFramework.PlatformTestUtil;
import top.mcfpp.intellij.lang.McfppNamedElement;
import top.mcfpp.intellij.mni.McfppJavaFixtureTestCase;
import java.util.Arrays;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class PackResourceIntegrationTest extends McfppJavaFixtureTestCase {
    private PsiFile config;
    @Override protected void setUp() throws Exception {
        super.setUp();
        config = myFixture.addFileToProject("mcfpp.toml", """
                schema = 1
                name = "demo"
                namespace = "demo"
                sourcePath = "src/main/mcfpp"
                dataPath = "src/main/resources/data"
                assetsPath = "src/main/resources/assets"
                [entrypoints]
                "demo:on_use" = "demo:handleUse"
                """);
    }
    private PsiFile raw() { return myFixture.addFileToProject("src/main/resources/data/demo/function/raw.mcfunction", "say raw\n"); }
    private PsiFile callback() { return myFixture.addFileToProject("src/main/mcfpp/main.mcfpp", "func handleUse() {}\n"); }

    public void testResourceAnnotationCompletesItsNameAndKindAndShowsParameterInfo() {
        myFixture.configureByText("annotation.mcfpp", "func use(first: int, @<caret>id: string) {}");
        completeResourceItem("@Resource");
        myFixture.checkResult("func use(first: int, @Resource(\"<caret>\") id: string) {}");
        String hint = myFixture.getParameterInfoAtCaret();
        assertNotNull(hint);
        assertTrue(hint, hint.contains("@Resource(<b>kind: string</b>)"));

        myFixture.configureByText("annotation.mcfpp", "func use(@Resource(\"ef<caret>\") id: string) {}");
        completeResourceItem("effect");
        myFixture.checkResult("func use(@Resource(\"effect<caret>\") id: string) {}");
    }

    private void completeResourceItem(String label) {
        var choices = myFixture.completeBasic();
        if (choices != null) {
            var item = Arrays.stream(choices).filter(choice -> choice.getLookupString().equals(label)).findFirst().orElseThrow();
            myFixture.getLookup().setCurrentItem(item);
            myFixture.finishLookup('\n');
        }
    }

    private PsiReference reference(PsiFile file, String text) {
        var ref = file.findReferenceAt(file.getText().indexOf(text) + 2); assertNotNull(file.getName() + ": " + text, ref); return ref;
    }

    public void testResourceCompletionNavigatesToAnArchivedDependency() throws Exception {
        Path root = com.intellij.openapi.util.io.FileUtil.createTempDirectory("mcfpp-pack-navigation", null, true).toPath();
        Path archive = root.resolve("vendor.zip");
        try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new ZipEntry("pack.mcmeta"));
            zip.write("""
                    {"pack":{"min_format":[121,0],"max_format":[121,0]}}
                    """.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("data/vendor/function/imported.mcfunction"));
            zip.write("say from dependency\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        Files.writeString(root.resolve("mcfpp.toml"), """
                schema = 1
                namespace = "demo"
                version = "26.3"
                sourcePath = "."
                [[packs]]
                id = "vendor"
                kind = "datapack"
                path = "vendor.zip"
                """);
        Path caller = root.resolve("caller.mcfpp");
        Files.writeString(caller, "func caller() {\n/function vendor:imported\n}\n");
        var fs = com.intellij.openapi.vfs.LocalFileSystem.getInstance();
        assertNotNull(fs.refreshAndFindFileByNioFile(root.resolve("mcfpp.toml")));
        var source = fs.refreshAndFindFileByNioFile(caller);
        assertNotNull(source);
        var file = PsiManager.getInstance(getProject()).findFile(source);
        assertNotNull(file);
        var key = new top.mcfpp.api.resources.PackResources.Key("function", "vendor:imported");
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (!PackResourceIndex.forFile(file).definitions.containsKey(key) && System.nanoTime() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
            Thread.sleep(20);
        }
        var resolved = reference(file, "vendor:imported").resolve();
        assertInstanceOf(resolved, PsiFile.class);
        assertEquals("say from dependency\n", resolved.getText());
        myFixture.configureFromExistingVirtualFile(source);
        myFixture.getEditor().getCaretModel().moveToOffset(file.getText().indexOf("vendor:") + "vendor:".length());
        var items = myFixture.completeBasic();
        if (items != null) assertTrue(Arrays.stream(items).anyMatch(item -> item.getLookupString().equals("vendor:imported")));
    }
    public void testCommandsAndJsonNavigateAcrossLanguagesAndResourceKinds() {
        var function = raw(); var callback = callback();
        var command = myFixture.addFileToProject("src/main/resources/data/demo/function/caller.mcfunction", "execute as @s run function demo:raw\nfunction demo:on_use\n");
        var index = PackResourceIndex.forFile(command); assertNotNull("No project config for " + command.getVirtualFile(), index);
        assertNotNull(index.configuration + " / " + command.getVirtualFile(), index.owner(command));
        assertFalse(index.configuration.toString(), index.definitions.isEmpty());
        assertEquals(function, reference(command, "demo:raw").resolve());
        var target = reference(command, "demo:on_use").resolve();
        assertInstanceOf(target, McfppNamedElement.class); assertEquals(callback, target.getContainingFile());
        var advancement = myFixture.addFileToProject("src/main/resources/data/demo/advancement/use.json", "{\"rewards\":{\"function\":\"demo:on_use\"}}");
        assertEquals(target, reference(advancement, "demo:on_use").resolve());
        var model = myFixture.addFileToProject("src/main/resources/assets/demo/models/item/wand.json", "{\"parent\":\"minecraft:item/generated\"}");
        var item = myFixture.addFileToProject("src/main/resources/assets/demo/items/wand.json", "{\"model\":{\"type\":\"minecraft:model\",\"model\":\"demo:item/wand\"}}");
        assertEquals(model, reference(item, "demo:item/wand").resolve());
        var mcfpp = myFixture.addFileToProject("src/main/mcfpp/caller.mcfpp", "func caller() {\n    /function demo:raw\n}\n");
        assertEquals(function, reference(mcfpp, "demo:raw").resolve());
    }
    public void testResourceCompletionReplacesWholeNamespacedId() {
        raw(); callback();
        var file = myFixture.addFileToProject("src/main/resources/data/demo/function/caller.mcfunction", "function demo:r\n");
        myFixture.configureFromExistingVirtualFile(file.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(file.getText().indexOf("demo:r") + 6);
        var items = myFixture.completeBasic();
        if (items != null) {
            var item = Arrays.stream(items).filter(i -> i.getLookupString().equals("demo:raw")).findFirst().orElseThrow();
            myFixture.getLookup().setCurrentItem(item); myFixture.finishLookup('\n');
        }
        assertEquals("function demo:raw\n", myFixture.getFile().getText());
    }
    public void testFileRenameUpdatesRawMcfppAndJsonCallers() {
        var function = raw();
        var command = myFixture.addFileToProject("src/main/resources/data/demo/function/caller.mcfunction", "function demo:raw\n");
        var tag = myFixture.addFileToProject("src/main/resources/data/demo/tags/function/actions.json", "{\"values\":[\"demo:raw\"]}");
        var source = myFixture.addFileToProject("src/main/mcfpp/caller.mcfpp", "func caller() {\n/function demo:raw\n}\n");
        assertEquals(3, ReferencesSearch.search(function).findAll().size());
        myFixture.renameElement(function, "renamed.mcfunction");
        assertTrue(command.getText(), command.getText().contains("demo:renamed"));
        assertTrue(tag.getText(), tag.getText().contains("demo:renamed"));
        assertTrue(source.getText(), source.getText().contains("demo:renamed"));
    }
    public void testCallbackRenameChangesConfigTargetAndPreservesPublicId() {
        var function = callback();
        var command = myFixture.addFileToProject("src/main/resources/data/demo/function/caller.mcfunction", "function demo:on_use\n");
        var target = PsiTreeUtil.getParentOfType(function.findElementAt(function.getText().indexOf("handleUse")), McfppNamedElement.class, false);
        assertNotNull(target);
        myFixture.renameElement(target, "handleWand");
        assertTrue(config.getText(), config.getText().contains("\"demo:on_use\" = \"demo:handleWand\""));
        assertEquals("function demo:on_use\n", command.getText());
        assertNotNull(reference(command, "demo:on_use").resolve());
    }
    public void testMissingDiagnosticsRespectTypeOptionalTagAndUnsavedChanges() {
        raw();
        var file = myFixture.addFileToProject("src/main/resources/data/demo/function/caller.mcfunction", "function demo:missing\nsay function demo:ignored\n");
        myFixture.configureFromExistingVirtualFile(file.getVirtualFile());
        assertTrue(myFixture.doHighlighting().stream().anyMatch(info -> "Missing function resource: demo:missing".equals(info.getDescription())));
        var index = PackResourceIndex.forFile(file);
        assertTrue(index.missing(index.references(file).getFirst()));
        var definition = myFixture.addFileToProject("src/main/resources/data/demo/function/missing.mcfunction", "say created\n");
        assertEquals(definition, reference(file, "demo:missing").resolve());
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            var document = PsiDocumentManager.getInstance(getProject()).getDocument(file);
            document.setText("function demo:raw\n"); PsiDocumentManager.getInstance(getProject()).commitDocument(document);
        });
        assertFalse(PackResourceIndex.forFile(file).missing(PackResourceIndex.forFile(file).references(file).getFirst()));
    }
    public void testResourceSchemasCompleteModelFields() {
        var file = myFixture.addFileToProject("src/main/resources/assets/demo/models/item/wand.json", "{  }");
        myFixture.configureFromExistingVirtualFile(file.getVirtualFile()); myFixture.getEditor().getCaretModel().moveToOffset(2);
        var items = myFixture.completeBasic(); assertNotNull(items);
        assertTrue(Arrays.stream(items).anyMatch(item -> item.getLookupString().replace("\"", "").equals("textures")));
    }
    public void testModelCompletionAndTextureRenameStayInTheirResourceKind() {
        var texture = myFixture.addFileToProject("src/main/resources/assets/demo/textures/item/wand.png", "fixture");
        var model = myFixture.addFileToProject("src/main/resources/assets/demo/models/item/wand.json", "{\"textures\":{\"layer0\":\"demo:item/wand\"}}");
        myFixture.addFileToProject("src/main/resources/data/demo/function/wand.mcfunction", "say other kind\n");
        assertEquals(texture, reference(model, "demo:item/wand").resolve());
        var item = myFixture.addFileToProject("src/main/resources/assets/demo/items/wand.json", "{\"model\":{\"type\":\"minecraft:model\",\"model\":\"demo:item/\"}}");
        myFixture.configureFromExistingVirtualFile(item.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(item.getText().indexOf("demo:item/") + 10);
        var items = myFixture.completeBasic();
        if (items != null) {
            var choice = Arrays.stream(items).filter(i -> i.getLookupString().equals("demo:item/wand")).findFirst().orElseThrow();
            myFixture.getLookup().setCurrentItem(choice); myFixture.finishLookup('\n');
        }
        assertTrue(item.getText(), item.getText().contains("\"model\":\"demo:item/wand\""));
        myFixture.renameElement(texture, "staff.png");
        assertTrue(model.getText(), model.getText().contains("demo:item/staff"));
        assertTrue(item.getText(), item.getText().contains("demo:item/wand"));
    }
    public void testConflictingGeneratedFunctionIsReported() {
        callback();
        var file = myFixture.addFileToProject("src/main/resources/data/demo/function/handle_use.mcfunction", "say collision\n");
        myFixture.configureFromExistingVirtualFile(file.getVirtualFile());
        assertTrue(myFixture.doHighlighting().stream().anyMatch(info -> "Resource conflicts with compiler output: demo:handle_use".equals(info.getDescription())));
    }

    public void testResourceArgumentNavigatesAndWarnsOnlyForAnnotatedCalls() {
        var function = raw();
        var file = myFixture.addFileToProject("src/main/mcfpp/caller.mcfpp", """
                func run(@Resource("function") id: string) {}
                func say(id: string) {}
                func caller() {
                    run("demo:raw");
                    run("demo:missing");
                    say("demo:ignored");
                }
                """);
        myFixture.configureFromExistingVirtualFile(file.getVirtualFile());
        assertEquals(function, reference(file, "demo:raw").resolve());
        var literal = file.findElementAt(file.getText().indexOf("demo:raw"));
        assertNotNull(literal.getReference());
        assertEquals(function, literal.getReference().resolve());
        assertNull(file.findReferenceAt(file.getText().indexOf("demo:ignored") + 2));
        var warnings = myFixture.doHighlighting().stream()
                .filter(info -> info.getDescription() != null && info.getDescription().startsWith("Missing function resource:"))
                .toList();
        assertEquals(1, warnings.size());
        assertEquals(com.intellij.lang.annotation.HighlightSeverity.WARNING, warnings.getFirst().getSeverity());
        assertEquals("Missing function resource: demo:missing", warnings.getFirst().getDescription());
    }

    public void testResourceArgumentCompletionReplacesTheLiteralContents() {
        raw();
        var file = myFixture.addFileToProject("src/main/mcfpp/caller.mcfpp", """
                func run(@Resource("function") id: string) {}
                func caller() { run("demo:rxx"); }
                """);
        myFixture.configureFromExistingVirtualFile(file.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(file.getText().indexOf("demo:rxx") + "demo:r".length());
        var items = myFixture.completeBasic();
        if (items != null) {
            var item = Arrays.stream(items).filter(candidate -> candidate.getLookupString().equals("demo:raw")).findFirst().orElseThrow();
            myFixture.getLookup().setCurrentItem(item);
            myFixture.finishLookup('\n');
        }
        assertTrue(myFixture.getFile().getText(), myFixture.getFile().getText().contains("run(\"demo:raw\");"));
    }

    public void testMinecraftRegistryCompletionUsesTheProjectVersion() {
        var file = myFixture.addFileToProject("src/main/mcfpp/caller.mcfpp", """
                func effect(@Resource("effect") id: string) {}
                func caller() { effect("spe"); }
                """);
        myFixture.configureFromExistingVirtualFile(file.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(file.getText().indexOf("\"spe\"") + 4);
        var items = myFixture.completeBasic();
        if (items != null) {
            var item = Arrays.stream(items).filter(candidate -> candidate.getLookupString().equals("minecraft:speed")).findFirst().orElseThrow();
            myFixture.getLookup().setCurrentItem(item);
            myFixture.finishLookup('\n');
        }
        assertTrue(myFixture.getFile().getText(), myFixture.getFile().getText().contains("effect(\"minecraft:speed\");"));
    }
}
