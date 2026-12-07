package top.mcfpp.intellij.lang;

import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.vfs.JarFileSystem;
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import top.mcfpp.intellij.mni.McfppLibraryRootsProvider;

public final class McfppNbtProjectionTest extends BasePlatformTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        for (var root : McfppLibraryRootsProvider.mcfppSourceRoots(getProject())) {
            if (root.getFileSystem() instanceof JarFileSystem) {
                VfsRootAccess.allowRootAccess(getTestRootDisposable(),
                        JarFileSystem.getInstance().getVirtualFileForJar(root).getPath());
            }
        }
    }

    public void testResolvesSavedViewsWithEscapedFieldsAndIndexedReferences() {
        var file = myFixture.configureByText("projection.mcfpp", """
                data Schema {
                    var `a.b: data`: list<double>
                }
                func asView(address: NBTRef<Schema>): NBTView<Schema> {
                    return address.view<Schema>()
                }
                func test() {
                    var address = nbtStorageRef<Schema>("example:data", "state")
                    var view = asView(address)
                    var saved = view.`a.b: data`
                    <caret>
                }
                """);
        int offset = myFixture.getCaretOffset();
        assertEquals("NBTView<Schema>", McfppTemplateLiterals.expressionType(file, "address.view<Schema>()", offset));
        assertEquals("NBTRef<list<double>>", McfppTemplateLiterals.expressionType(file, "view.`a.b: data`", offset));
        assertEquals("NBTRef<double>", McfppTemplateLiterals.expressionType(file, "saved[0]", offset));
        assertEquals("NBTRef<int>", McfppTemplateLiterals.expressionType(file, "saved.path<int>(\"[0]\")", offset));
    }

    public void testRefreshesProjectionFieldsWhenTheTargetChanges() {
        var config = myFixture.addFileToProject("mcfpp.json", "{\"version\":\"26.3\"}");
        var file = myFixture.addFileToProject("src/projection.mcfpp", """
                data Schema {
                #if MC >= 26.3
                    var modern: int
                #else
                    var legacy: float
                #endif
                }
                """);
        assertEquals(java.util.List.of("modern"), fieldNames(file));
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            var manager = PsiDocumentManager.getInstance(getProject());
            var document = manager.getDocument(config);
            assertNotNull(document);
            document.setText("{\"version\":\"1.21.8\"}");
            manager.commitDocument(document);
            FileDocumentManager.getInstance().saveDocument(document);
        });
        assertEquals(java.util.List.of("legacy"), fieldNames(file));
    }

    public void testRenamesEscapedReferenceAsOneSourceToken() {
        var file = myFixture.configureByText("rename.mcfpp", """
                data Schema {
                    var `a.b`: int
                }
                func test(view: NBTView<Schema>) {
                    view.`a.<caret>b`
                }
                """);
        int offset = myFixture.getCaretOffset();
        var use = file.findElementAt(offset);
        assertNotNull(use);
        var targets = McfppSymbolResolver.resolve(use);
        assertEquals(1, targets.size());
        var docs = new McfppDocumentationTargetProvider().documentationTargets(file, offset);
        assertEquals(1, docs.size());
        assertEquals("<code>`a.b`: NBTRef&lt;int&gt;</code>", docs.getFirst().computeDocumentationHint());
        myFixture.renameElementAtCaret("data");
        assertTrue(file.getText().contains("var `data`: int"));
        assertTrue(file.getText().contains("view.`data`"));
    }

    public void testCompletesEntitySchemaInTypedExecutorContext() {
        myFixture.configureByText(McfppFileType.INSTANCE, """
                func test(zombie: EntityRef<Zombie>) {
                    zombie.withEntityCtx { ctx ->
                        ctx.executor.dat().<caret>
                    }
                }
                """);
        myFixture.completeBasic();
        assertContainsElements(myFixture.getLookupElementStrings(), "Air", "Motion", "Health", "UUID", "path", "view");
    }

    public void testCompletesSchemaOfBoundBlock() {
        myFixture.configureByText(McfppFileType.INSTANCE, """
                data FixtureBlock { var Count: int }
                context(frame: PosContext)
                func test() {
                    frame.block.dat<FixtureBlock>().<caret>
                }
                """);
        myFixture.completeBasic();
        assertContainsElements(myFixture.getLookupElementStrings(), "Count", "path", "view");
    }

    public void testExpectedReturnCompletesUnboundTypeParameters() {
        var file = myFixture.configureByText(McfppFileType.INSTANCE, """
                data Schema { var Count: int }
                func seed<T>(): T { return 7 }
                func identity<T>(input: T): T { return input }
                """);
        var model = McfppFileModels.get(file);
        assertEquals("int", McfppCallableInfo.resultOf(model, "seed()", null, "int", ignored -> null));
        assertEquals("string", McfppCallableInfo.resultOf(model, "identity(\"test\")", null, "int", ignored -> "string"));
        assertEquals("Schema", McfppCallableInfo.resultOf(model, "seed<Schema>()", null, "int", ignored -> null));
    }

    private static java.util.List<String> fieldNames(com.intellij.psi.PsiFile file) {
        return McfppTemplateLiterals.memberFields(file, "NBTView<Schema>", file.getTextLength()).stream()
                .map(field -> field.symbol().name()).toList();
    }
}
