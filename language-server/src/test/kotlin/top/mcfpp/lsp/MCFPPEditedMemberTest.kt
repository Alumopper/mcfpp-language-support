package top.mcfpp.lsp

import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.MessageActionItem
import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.ShowMessageRequestParams
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.services.LanguageClient
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.io.path.writeText

class MCFPPEditedMemberTest {
    @TempDir lateinit var root: Path

    @Test fun `completion checks the edited call chain against its current scope`() {
        root.resolve("mcfpp.toml").writeText("schema=1\nname=\"probe\"\nnamespace=\"probe\"\nversion=\"26.3\"\n")
        val uri = root.resolve("src/main/mcfpp/probe.mcfpp").toUri().toString()
        val server = MCFPPLanguageServer()
        val ready = CompletableFuture<PublishDiagnosticsParams>()
        server.connect(object : LanguageClient {
            override fun telemetryEvent(value: Any?) = Unit
            override fun publishDiagnostics(value: PublishDiagnosticsParams) { if (value.uri == uri) ready.complete(value) }
            override fun showMessage(value: MessageParams) = Unit
            override fun showMessageRequest(value: ShowMessageRequestParams): CompletableFuture<MessageActionItem> =
                CompletableFuture.completedFuture(null)
            override fun logMessage(value: MessageParams) = Unit
        })
        server.initialize(InitializeParams().apply { rootUri = root.toUri().toString() }).get()
        val service = server.textDocumentService
        val source = """
            data ProbeData { var Thrower: IntArray }
            context(slot: EntityContext)
            func main() {
                slot.executor.dat<ProbeData>().Thrower.remove()
                slot.executor.addTag("occupied")
            }
        """.trimIndent()
        service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri, "mcfpp", 1, source)))
        val edited = source.replace("Thrower.remove()", "")
        val caret = Position(3, edited.lines()[3].length)
        fun complete(version: Int, text: String): Set<String> {
            service.didChange(DidChangeTextDocumentParams(VersionedTextDocumentIdentifier(uri, version),
                listOf(TextDocumentContentChangeEvent(text))))
            val items = service.completion(CompletionParams(TextDocumentIdentifier(uri), caret)).get(10, TimeUnit.SECONDS)
            return (items.left ?: items.right.items).mapTo(mutableSetOf()) { it.label }
        }
        try {
            ready.get(20, TimeUnit.SECONDS)
            val before = MCFPPDocumentIndex.analyze(uri, source)
            assertNotNull(MCFPPFunctionEdit.find(before, edited, caret))
            val members = complete(2, edited)
            assertTrue("Thrower" in members, members.toString())
            assertFalse("Thrower" in complete(3, edited.replace("EntityContext", "PosContext")))
            val parsed = MCFPPDocumentIndex.analyze(uri, edited)
            assertTrue(parsed.referenceOccurrencesByName["addTag"].orEmpty().single().isCall)
            assertTrue(parsed.receiverBefore(Position(4, edited.lines()[4].indexOf("addTag"))) == "slot.executor")
            assertTrue(parsed.parserDiagnostics.any { it.range.start.line == 3 && "Expected a member name" in it.message })
        } finally {
            server.shutdown().get()
        }
    }

    @Test fun `extra closing brace while editing still produces parser diagnostics`() {
        val analysis = MCFPPDocumentIndex.analyze("file:///main.mcfpp", "func main() {\n    @s.\n}\n}")
        assertTrue(analysis.parserDiagnostics.isNotEmpty())
        assertTrue(analysis.topLevelSymbols.any { it.name == "main" })
    }
}
