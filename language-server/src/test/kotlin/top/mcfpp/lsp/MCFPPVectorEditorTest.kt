package top.mcfpp.lsp

import org.eclipse.lsp4j.*
import kotlin.test.*

class MCFPPVectorEditorTest {
    @Test fun vectorsCanBeWrittenAsNbt() {
        val editor = Editor("""
            func sample(two: fvec2, three: fvec3, four: fvec4) {
                var result: nbt = two
                result = three
                result = four
            }
        """.trimIndent())
        val errors = MCFPPDiagnosticsAndTokensHandler(editor.workspace).collectDiagnostics(editor.analysis)
            .filter { it.severity == DiagnosticSeverity.Error }
        assertTrue(errors.isEmpty(), errors.joinToString("\n") { it.message })
    }

    @Test fun infersVectorResultsAndCompletesLength() {
        val editor = Editor("""
            func sample(v: vec3, i: int) {
                var a: ivec3 = v
                var b = fvec3(1, 2.5, 3)
                var scale = 2 * b
                var component = scale[i]
                var magnitude = scale.length()
            }
        """.trimIndent())
        val checker = editor.workspace.typeChecker(editor.analysis)
        for ((name, type) in mapOf("b" to "fvec3", "scale" to "fvec3", "component" to "float", "magnitude" to "float")) {
            assertEquals(type, checker.declarationType(editor.analysis.symbols.single { it.name == name }), name)
        }
        assertEquals(emptyList(), MCFPPDiagnosticsAndTokensHandler(editor.workspace).collectDiagnostics(editor.analysis).map { it.message })
        assertTrue(Editor("func sample(v: ivec3) { v.len }").completeAfter("v.len").any { it.label == "length" })
    }

    @Test fun showsConstructorSignatureAndGatesCompletionsByTarget() {
        val editor = Editor("func sample() { var v: fvec5 = fvec5(1, 2, 3, 4, 5) }")
        val signature = MCFPPHoverAndSignatureHandler(editor.workspace).signatureHelp(
            SignatureHelpParams(editor.document, editor.after("fvec5(1, ")), editor.analysis)
        assertEquals(5, assertNotNull(signature).signatures.single().parameters.size)
        assertContains(signature.signatures.single().label, "component2: float")
        assertTrue(Editor("func sample(v: fv) {}").completeAfter("v: fv").any { it.label == "fvec3" })
        assertFalse(Editor("func sample(v: fv) {}", "26.2").completeAfter("v: fv").any { it.label == "fvec3" })
    }

    @Test fun reportsInvalidDimensionArityAndTarget() {
        val editor = Editor("""
            func sample(v: ivec0) {
                var tooFew = ivec3(1, 2)
                var wrongType = ivec2(1, 2.5)
            }
        """.trimIndent())
        val messages = MCFPPDiagnosticsAndTokensHandler(editor.workspace).collectDiagnostics(editor.analysis).map { it.message }
        assertTrue(messages.any { "dimension must be" in it }, messages.toString())
        assertTrue(messages.any { "requires 3 components" in it }, messages.toString())
        assertTrue(messages.any { "component must be 'int'" in it }, messages.toString())
        val legacy = Editor("func sample(v: fvec2) {}", "26.2")
        assertTrue(MCFPPDiagnosticsAndTokensHandler(legacy.workspace).collectDiagnostics(legacy.analysis)
            .any { "require Minecraft 26.3" in it.message })
    }

    private class Editor(val source: String, version: String = "26.3") {
        val document = TextDocumentIdentifier("file:///vectors.mcfpp")
        val analysis = MCFPPDocumentIndex.analyze(document.uri, source, version)
        val workspace = MCFPPWorkspaceView(MCFPPProjectIndex()) { mapOf(document.uri to analysis) }
        fun after(marker: String) = offsetToPosition(source, source.indexOf(marker) + marker.length)
        fun completeAfter(marker: String) =
            MCFPPCompletionHandler(workspace).completion(CompletionParams(document, after(marker)), analysis).left
    }
}
