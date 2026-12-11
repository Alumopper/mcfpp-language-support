package top.mcfpp.lsp

import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentPositionParams
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MCFPPSyntaxRecoveryTest {
    private val uri = "file:///recovery.mcfpp"

    @Test fun nextFunctionStillResolvesAndReportsItsOwnErrors() {
        val text = "func first() {\r\n    var label = \"😀\"\r\n" +
            "func next() { missing() }\r\nfunc caller() { next() }"
        val document = MCFPPDocumentIndex.analyze(uri, text)
        val workspace = MCFPPWorkspaceView(MCFPPProjectIndex()) { mapOf(uri to document) }
        val problem = document.parserDiagnostics.single()
        assertEquals(Position(1, text.lines()[1].length), problem.range.start)
        assertEquals("Expected '}'", problem.message)
        val call = Position(3, text.lines()[3].indexOf("next") + 2)
        val identifier = TextDocumentIdentifier(uri)
        val definition = MCFPPNavigationHandler(workspace)
            .definition(TextDocumentPositionParams(identifier, call), document).left.single()
        assertEquals(Position(2, 5), definition.range.start)
        val completion = MCFPPCompletionHandler(workspace).completion(CompletionParams(identifier, call), document)
        assertTrue((completion.left ?: completion.right.items).any { it.label == "next" })
        val diagnostics = MCFPPDiagnosticsAndTokensHandler(workspace).collectDiagnostics(document)
        assertTrue(diagnostics.any { it.range.start.line == 2 && "missing" in it.message }, diagnostics.toString())
    }

    @Test fun quotedDeclarationsAndInactiveBranchesDoNotBecomeSymbols() {
        val document = MCFPPDocumentIndex.analyze(uri,
            "#if MC >= 26.1\nfunc first(){\nvar label = \"\"\"\nfunc phantom() {}\n\"\"\"\n}\n" +
                "#else\nfunc inactive(){}\n", "26.3")
        assertEquals(listOf("first"), document.topLevelSymbols.map { it.name })
        assertEquals(listOf("Missing #endif"), document.parserDiagnostics.map { it.message })
    }

    @Test fun incompleteSignatureKeepsTheNameAndTheNextDeclaration() {
        val document = MCFPPDocumentIndex.analyze(uri, "func first(x: int\nfunc next(){}")
        assertTrue(document.symbols.any { it.name == "first" })
        assertTrue(document.topLevelSymbols.any { it.name == "next" })
        assertFalse(document.parserDiagnostics.any { it.range.start.line > 0 })
    }
}
