package top.mcfpp.intellij.lang;

import com.intellij.testFramework.fixtures.BasePlatformTestCase;

public final class McfppVectorEditorTest extends BasePlatformTestCase {
    @Override protected void setUp() throws Exception {
        super.setUp();
        var archives = com.intellij.openapi.vfs.JarFileSystem.getInstance();
        for (var root : top.mcfpp.intellij.mni.McfppLibraryRootsProvider.mcfppSourceRoots(getProject())) {
            if (root.getFileSystem() == archives)
                com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(
                        getTestRootDisposable(), archives.getVirtualFileForJar(root).getPath());
        }
    }

    public void testVectorCompletionUsesInferredReceiverAndInsertsCall() {
        configure("""
                func probe() {
                    var position = fvec3(1, 2, 3)
                    var scaled = 2 * position
                    scaled.len<caret>
                }
                """);
        assertEquals("fvec3", McfppTemplateLiterals.expressionType(myFixture.getFile(), "scaled", myFixture.getCaretOffset()));
        assertEquals("float", McfppTemplateLiterals.expressionType(myFixture.getFile(), "scaled[1]", myFixture.getCaretOffset()));
        myFixture.completeBasic();
        assertTrue(myFixture.getFile().getText(), myFixture.getFile().getText().contains("scaled.length()"));
    }

    public void testConstructorIsATypeTokenAndHasParameterInfo() {
        configure("func probe() { var vector: ivec3 = vec3(1, <caret>2, 3) }");
        var call = McfppCallContext.atCaret(myFixture.getFile(), myFixture.getCaretOffset());
        assertNotNull(call);
        assertEquals(McfppTokenTypes.TYPE_KEYWORD, call.callee().getNode().getElementType());
        var callable = McfppSymbolResolver.findCallables(call.callee()).getFirst();
        assertEquals("vec3(component1: int, component2: int, component3: int): ivec3", callable.signature());
        assertEquals(1, call.currentArgument());
    }

    private void configure(String source) {
        myFixture.addFileToProject("mcfpp.toml", "schema = 1\nversion = \"26.3\"\nsourcePath = \".\"\n");
        myFixture.addFileToProject("vectors.mcfpp", source);
        myFixture.configureFromTempProjectFile("vectors.mcfpp");
    }
}
