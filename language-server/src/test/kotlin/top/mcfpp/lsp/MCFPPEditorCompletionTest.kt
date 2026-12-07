package top.mcfpp.lsp

import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.InsertTextFormat
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentIdentifier
import kotlin.test.*

class MCFPPEditorCompletionTest {
    @Test fun memberCompletionInsertsOneCallAndLeavesFieldsAlone() {
        val declarations = "data Counter { var amount: int = 0; func adjust(value: int) {} }"
        fun complete(use: String) = completions("$declarations\nfunc run(counter: Counter) { $use }")
        val method = complete("counter.ad§").single { it.label == "adjust" }
        assertEquals(InsertTextFormat.Snippet, method.insertTextFormat)
        assertEquals("adjust(\$0)", method.insertText)
        assertEquals("adjust", complete("counter.ad§(2)").single { it.label == "adjust" }.insertText)
        assertEquals("amount", complete("counter.am§").single { it.label == "amount" }.insertText)
    }

    @Test fun qualifiedGenericArgumentsUseShortNameAndAddAnImport() {
        val source = "func choose<T>() {}\nfunc run() { choose<sample.models:Wid§>() }"
        val item = completions(source).single()
        assertEquals("Widget", item.label)
        assertEquals("Widget", item.textEdit.left.newText)
        assertEquals(Position(1, source.lines()[1].indexOf("sample.models:")), item.textEdit.left.range.start)
        assertEquals("import sample.models:Widget\n", item.additionalTextEdits.single().newText)

        val conflict = completions("data Widget {}\n$source").single()
        assertTrue(conflict.additionalTextEdits.isNullOrEmpty())
        assertNull(conflict.textEdit)
    }

    @Test fun functionFragmentKeepsTheImportHeaderInTheOriginalFile() {
        val uri = "file:///app.mcfpp"
        val code = "namespace app\nimport sample.models:buildWidget\nfunc choose<T>() {}\nfunc run() { choose<placeholder>() }"
        val previous = MCFPPDocumentIndex.analyze(uri, code)
        val text = code.replace("placeholder", "Wid")
        val position = offsetToPosition(text, text.indexOf("Wid>") + 3)
        val fragment = assertNotNull(MCFPPFunctionEdit.find(previous, text, position)?.analyze(previous, text) {})
        val workspace = MCFPPWorkspaceView(MCFPPProjectIndex()) { mapOf(uri to previous, library.uri to library) }
        val item = MCFPPCompletionHandler(workspace).completion(CompletionParams(TextDocumentIdentifier(uri), position), fragment)
            .left.single { it.label == "Widget" }
        assertEquals(Position(1, 0), item.additionalTextEdits.single().range.start)
        assertEquals("Widget", item.textEdit.left.newText)
    }

    @Test fun completionRanksScopeThenExpectedReturnAndAssignmentType() {
        val prefix = """
            namespace app
            import sample.shared:answerImported
            func answerFile(): int { return 0 }
        """.trimIndent()
        for (usage in listOf("return ans§", "var value: int = ans§; return value")) {
            val items = completions("""
                $prefix
                func run(): int {
                    var answerAWrong = "bad"
                    var answerZRight = 1
                    $usage
                }
            """.trimIndent()).filter { it.label.startsWith("answer") }
            assertEquals(listOf("answerZRight", "answerAWrong", "answerFile", "answerImported", "answerUnimported"), items.map { it.label })
            assertEquals(items.map { it.sortText }.sorted(), items.map { it.sortText })
        }
    }

    @Test fun completionKeepsTheNearestLocalWhenNamesAreShadowed() {
        val item = completions("""
            func run(value: int) {
                if true {
                    var value: string = "inner"
                    val§
                }
            }
        """.trimIndent()).single { it.label == "value" }
        assertEquals("string", item.detail)
    }

    @Test fun importsOfferNamespacesSymbolsAndWildcard() {
        val namespace = completions("namespace app\nimport sample.mo§\n").single { it.label == "sample.models" }
        assertEquals("sample.models:", namespace.textEdit.left.newText)
        val names = completions("namespace app\nimport sample.models:§\n").associateBy { it.label }
        assertEquals("Widget", names.getValue("Widget").textEdit.left.newText)
        assertEquals("*", names.getValue("*").textEdit.left.newText)
    }

    @Test fun nestedTypeArgumentCompletionAddsAnImportInTheHeader() {
        val source = "namespace app\nimport z:Z\n\ndata Box<T> {}\nfunc run(local: list<Box<Wid§>>) {}"
        val item = completions(source).single()
        assertEquals("Widget", item.label)
        assertEquals("Widget", item.textEdit.left.newText)
        val added = item.additionalTextEdits.single()
        assertEquals(Position(1, 0), added.range.start)
        assertEquals("import sample.models:Widget\n", added.newText)

        val call = "func choose<T>() {}\nfunc run() { choose<Wid§>() }"
        assertEquals("import sample.models:Widget\n", completions(call).single { it.label == "Widget" }
            .additionalTextEdits.single().newText)
    }

    @Test fun functionCompletionUsesShortNameAndAddsAnImport() {
        val item = completions("namespace app\nimport sample.models:* as models\nfunc run() { buil§() }")
            .single { it.label == "buildWidget" }
        assertEquals("buildWidget", item.textEdit.left.newText)
        assertEquals("import sample.models:buildWidget\n", item.additionalTextEdits.single().newText)
        val conflicting = completions("namespace app\nfunc buildWidget() {}\nfunc run() { buil§() }")
            .single { it.detail == "sample.models:buildWidget" }
        assertEquals("sample.models:buildWidget", conflicting.textEdit.left.newText)
        assertTrue(conflicting.additionalTextEdits.isNullOrEmpty())
    }

    @Test fun misplacedTopLevelStatementHasOneActionableErrorAndPreservesLaterDeclarations() {
        val text = "func first() {}\nvar value = 1\nfunc last() {}\n"
        val analysis = MCFPPDocumentIndex.analyze("file:///order.mcfpp", text)
        val error = analysis.parserDiagnostics.single()
        assertEquals(Position(1, 0), error.range.start)
        assertContains(error.message, "above the first function or type declaration")
        assertTrue(analysis.topLevelSymbols.any { it.name == "last" })

        val incomplete = MCFPPDocumentIndex.analyze("file:///imports.mcfpp", "import sample.models:\nfunc last() {}")
        assertContains(incomplete.parserDiagnostics.single().message, "a symbol name or '*'")
        assertTrue(incomplete.topLevelSymbols.any { it.name == "last" })
    }

    private fun completions(source: String): List<CompletionItem> {
        val uri = "file:///app.mcfpp"
        val text = source.replace("§", "")
        val document = MCFPPDocumentIndex.analyze(uri, text)
        val shared = MCFPPDocumentIndex.analyze("file:///shared.mcfpp", "namespace sample.shared\nfunc answerImported(): int { return 0 }")
        val workspace = MCFPPWorkspaceView(MCFPPProjectIndex()) { mapOf(uri to document, library.uri to library, shared.uri to shared) }
        val params = CompletionParams(TextDocumentIdentifier(uri), offsetToPosition(text, source.indexOf('§')))
        return MCFPPCompletionHandler(workspace).completion(params, document).left
    }

    private val library = MCFPPDocumentIndex.analyze("file:///models.mcfpp",
        "namespace sample.models\ndata Widget {}\nfunc buildWidget() {}\nfunc answerUnimported(): int { return 0 }")
}
