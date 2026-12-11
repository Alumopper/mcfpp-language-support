package top.mcfpp.intellij.lang;

import top.mcfpp.intellij.mni.McfppJavaFixtureTestCase;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

public final class McfppAnnotationEditorTest extends McfppJavaFixtureTestCase {
    public void testDeclarationAndFieldAnnotationsUseTargetSpecificCompletion() {
        myFixture.configureByText("annotation.mcfpp", "@<caret>\n");
        var top = annotationLabels();
        assertTrue(top.toString(), top.containsAll(Set.of("@From", "@Tick", "@Load", "@Run")));
        assertFalse(top.toString(), top.contains("@Resource"));

        myFixture.configureByText("annotation.mcfpp", "data Example {\n    @<caret>\n}");
        assertTrue(annotationLabels().contains("@DataOnly"));

        myFixture.configureByText("annotation.mcfpp", "@Fr<caret>\ndata Example {}");
        var items = myFixture.completeBasic();
        if (items != null) {
            myFixture.getLookup().setCurrentItem(Arrays.stream(items)
                    .filter(item -> item.getLookupString().equals("@From")).findFirst().orElseThrow());
            myFixture.finishLookup('\n');
        }
        myFixture.checkResult("@From(\"<caret>\")\ndata Example {}");
    }

    public void testValidationAndNavigationShareTheRegisteredProvider() {
        var file = myFixture.configureByText("annotation.mcfpp", """
                import mcfpp.test:Disabled as Skip
                @Skip("temporarily")
                func testCase() {}
                @From(42)
                data Example {}
                @DataOnly
                func main() {}
                @UnknownAnnotation
                func second() {}
                func takes(@Resource("unknown kind") id: string) {}
                """);
        var highlights = myFixture.doHighlighting().stream().map(info -> info.getDescription())
                .filter(java.util.Objects::nonNull).collect(Collectors.toSet());
        assertTrue(highlights.toString(), highlights.stream().anyMatch(it -> it.startsWith("Invalid arguments for @From")));
        assertTrue(highlights.toString(), highlights.stream().anyMatch(it -> it.contains("@DataOnly is not allowed")));
        assertTrue(highlights.toString(), highlights.stream().anyMatch(it -> it.contains("Unknown annotation '@UnknownAnnotation'")));
        assertTrue(highlights.toString(), highlights.stream().anyMatch(it -> it.startsWith("Invalid arguments for @Resource")));
        assertFalse(highlights.toString(), highlights.stream().anyMatch(it -> it.contains("@Skip")));
        assertEquals("TestAnnotations.kt", targetFile(file, "@Skip"));
        assertEquals("From.kt", targetFile(file, "@From"));
        assertEquals("ResourceParameterSyntax.kt", targetFile(file, "@Resource"));
    }

    public void testManualEntryRequiresRunAndAStandaloneSignature() {
        var file = myFixture.configureByText("run.mcfpp", """
                func helper() {}
                @Run
                func start() {}
                @Run
                context(actor: EntityContext)
                func contextual() {}
                """);
        var source = file.getText();
        assertTrue(McfppAnnotations.isManualEntry(file, source.indexOf("start()")));
        assertFalse(McfppAnnotations.isManualEntry(file, source.indexOf("helper()")));
        assertFalse(McfppAnnotations.isManualEntry(file, source.indexOf("contextual()")));
    }

    public void testMalformedAnnotationArgumentsAreDetectedDuringParserRecovery() {
        myFixture.configureByText("annotation.mcfpp", "@From(\"host\"\ndata Example {}\n");
        assertTrue(myFixture.doHighlighting().stream().anyMatch(info ->
                "Expected ')' after annotation arguments".equals(info.getDescription())));
        myFixture.configureByText("annotation.mcfpp", "func inspect(@Resource(,) id: string) {}\n");
        var highlights = myFixture.doHighlighting();
        assertTrue(highlights.toString(), highlights.stream().anyMatch(info -> info.getDescription() != null &&
                info.getDescription().startsWith("Unexpected ','")));
    }

    public void testProjectAnnotationAliasResolvesToItsProviderSource() {
        myFixture.addFileToProject("mcfpp.toml", "schema = 1\nnamespace = \"demo\"\n");
        myFixture.addFileToProject(".mcfpp/annotations.json", """
                [{"namespace":"demo.tools","name":"Validate","targets":["NAMED_DATA"],
                    "signatures":[[{"name":"message","type":"string"}]],
                    "provider":"sample.Marker","sourceFile":"sample/Provider.java","sourceMember":"Marker"}]
                """);
        myFixture.addFileToProject("src/main/java/sample/Provider.java", "package sample; final class Marker {}\n");
        var source = myFixture.addFileToProject("src/main/mcfpp/main.mcfpp", """
                import demo.tools:Validate as Check
                @Check("ok")
                data Example {}
                """);
        myFixture.configureFromExistingVirtualFile(source.getVirtualFile());
        assertEquals("Provider.java", targetFile(myFixture.getFile(), "@Check"));
    }

    private Set<String> annotationLabels() {
        var items = myFixture.completeBasic();
        assertNotNull(items);
        return Arrays.stream(items).map(item -> item.getLookupString()).filter(name -> name.startsWith("@"))
                .collect(Collectors.toSet());
    }

    private static String targetFile(com.intellij.psi.PsiFile file, String name) {
        var reference = file.findReferenceAt(file.getText().indexOf(name) + 2);
        assertNotNull(name, reference);
        var target = reference.resolve();
        if (target == null) {
            var analysis = McfppAnnotations.in(file);
            var use = analysis.syntax().nameAt(reference.getElement().getTextOffset());
            var entry = use == null ? null : top.mcfpp.language.AnnotationCatalog.resolve(analysis.visible(), use.name(), use.target());
            var source = entry == null || entry.sourceFile() == null ? null :
                    top.mcfpp.intellij.mni.McfppLibraryRootsProvider.compilerSourceRoots(file.getProject()).stream()
                            .map(root -> root.findFileByRelativePath(entry.sourceFile())).filter(java.util.Objects::nonNull).findFirst().orElse(null);
            fail(name + " reference=" + reference.getClass().getSimpleName() + ", leaf=" + reference.getElement().getText() +
                    ", use=" + use + ", entry=" + entry + ", source=" + source);
        }
        return target.getContainingFile().getName();
    }
}
