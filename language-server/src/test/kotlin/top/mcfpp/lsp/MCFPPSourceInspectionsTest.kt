package top.mcfpp.lsp

import org.eclipse.lsp4j.DiagnosticTag
import org.eclipse.lsp4j.Range
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class MCFPPSourceInspectionsTest {
    @Test
    fun `ignore comments and writes but keep read locals imports and cross file calls`() {
        val library = analyze("library", """
            namespace dep
            func used(): int { return 2 }
            func extra(): int { return 3 }
        """)
        val client = analyze("client", """
            namespace caller
            import sample:usedElsewhere as work
            func caller() { work() }
        """)
        val main = analyze("main", """
            namespace sample
            import dep:used as value
            import dep:extra // retained comment
            func usedElsewhere(): int { return value() }
            @Run
            func entry() {
                var written: int = 1
                written = 2
                var used: int = value()
                used += 2
                var _ = used
            }
            func recursive() { recursive() }
        """)
        val workspace = workspace(main, library, client)
        val diagnostics = MCFPPSourceInspections(workspace, main).diagnostics {}
        assertEquals(setOf("written", "recursive", "import dep:extra"), diagnostics.map { text(main, it.range) }.toSet())
        val imported = diagnostics.single { it.code.left == UNUSED_IMPORT }
        assertEquals(listOf(DiagnosticTag.Unnecessary), imported.tags)
        val action = assertNotNull(MCFPPSourceQuickFixes(workspace, main).action(imported))
        val edit = action.edit.changes.getValue(main.uri).single()
        assertEquals("import dep:extra", text(main, edit.range))
        assertEquals("", edit.newText)
    }

    @Test
    fun `create a function with inferred parameters and create a missing data type`() {
        val main = analyze("main", """
            namespace sample
            func caller() {
                var count: int = 3
                missing(count, true)
                var point: Point
            }
        """)
        val workspace = workspace(main)
        val diagnostics = MCFPPDiagnosticsAndTokensHandler(workspace, true).collectDiagnostics(main)
        val fixes = MCFPPSourceQuickFixes(workspace, main)
        val missing = diagnostics.single { it.message == "Undefined symbol `missing`" }
        val function = assertNotNull(fixes.action(missing)).edit.changes.getValue(main.uri).single()
        assertContains(function.newText, "func missing(count: int, arg2: bool)")
        val point = diagnostics.single { it.message == "Undefined symbol `Point`" }
        val type = assertNotNull(fixes.action(point)).edit.changes.getValue(main.uri).single()
        assertContains(type.newText, "data Point {")
    }

    private fun workspace(vararg documents: MCFPPDocumentAnalysis) =
        MCFPPWorkspaceView(MCFPPProjectIndex()) { documents.associateBy { it.uri } }

    private fun analyze(name: String, source: String) =
        MCFPPDocumentIndex.analyze("file:///$name.mcfpp", source.trimIndent(), "26.3")

    private fun text(document: MCFPPDocumentAnalysis, range: Range): String = document.text.substring(
        MCFPPTextChanges.positionToOffset(document.text, range.start),
        MCFPPTextChanges.positionToOffset(document.text, range.end),
    )
}
