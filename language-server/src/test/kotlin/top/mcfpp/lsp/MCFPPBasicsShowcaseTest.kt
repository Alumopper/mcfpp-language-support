package top.mcfpp.lsp

import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.services.LanguageClient
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.*

class MCFPPBasicsShowcaseTest {
    @TempDir lateinit var root: Path

    private fun project(nested: Boolean = false): Path {
        val project = if (nested) root.resolve("01-language-basics") else root
        for (file in listOf("mcfpp.toml", "src/main/mcfpp/main.mcfpp", "src/test/mcfpp/basics_test.mcfpp")) {
            val destination = project.resolve(file)
            destination.parent.createDirectories()
            destination.writeText(javaClass.getResource("/showcase-basics/$file")!!.readText())
        }
        return project
    }

    private fun check(file: Path, action: (MCFPPLanguageServer, String, String, List<Diagnostic>) -> Unit) {
        val uri = file.toUri().toString()
        val source = file.readText()
        val received = LinkedBlockingQueue<List<Diagnostic>>()
        val server = MCFPPLanguageServer()
        server.connect(object : LanguageClient {
            override fun telemetryEvent(value: Any?) {}
            override fun publishDiagnostics(value: PublishDiagnosticsParams) {
                if (value.uri == uri) received.offer(value.diagnostics)
            }
            override fun showMessage(value: MessageParams) {}
            override fun showMessageRequest(value: ShowMessageRequestParams): CompletableFuture<MessageActionItem> = CompletableFuture.completedFuture(null)
            override fun logMessage(value: MessageParams) {}
        })
        server.initialize(InitializeParams().apply { rootUri = root.toUri().toString() }).get()
        try {
            server.textDocumentService.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri, "mcfpp", 1, source)))
            val diagnostics = assertNotNull(received.poll(20, TimeUnit.SECONDS), "No diagnostics for $uri")
            action(server, uri, source, diagnostics)
        } finally { server.shutdown().get() }
    }

    @Test fun `basics main resolves range bounds and selects float print overload`() {
        val main = project().resolve("src/main/mcfpp/main.mcfpp")
        check(main) { server, uri, source, diagnostics ->
            assertEquals(emptyList(), diagnostics.filter { it.severity == DiagnosticSeverity.Error }.map { it.message })
            val line = source.lines().indexOfFirst { "1..limit" in it }
            val position = Position(line, source.lines()[line].indexOf("limit") + 1)
            val definition = server.textDocumentService.definition(DefinitionParams(TextDocumentIdentifier(uri), position)).get().left.single()
            assertEquals(source.lines().indexOfFirst { "func sumTo" in it }, definition.range.start.line)
        }
    }

    @Test fun `test calls resolve main declarations with the main file closed`() {
        val test = project().resolve("src/test/mcfpp/basics_test.mcfpp")
        checkTestCalls(test)
    }

    @Test fun `opening the example collection discovers each nested project`() {
        val test = project(nested = true).resolve("src/test/mcfpp/basics_test.mcfpp")
        checkTestCalls(test)
    }

    @Test fun `intrinsic chains infer their results and reject unknown members`() {
        val main = project().resolve("src/main/mcfpp/main.mcfpp")
        main.writeText("""
            data Reward { var amount: int? }
            func accept(reward: Reward) {}
            func invoke(callback: () -> void) { callback() }
            func main() {
                var reward: Reward = {}
                accept(reward)
                var callback: () -> void = {}
                invoke(callback)
                var numbers = [1, 2]
                var names = numbers.filter { it > 0 }.map { "title" }
                var total = numbers.fold(0) { acc, n -> acc + n }
                var read = nbtStorageRef<int>("demo:test", "value").tryRead { value -> print(value) }
                "  text  ".trim().undefinedMember()
            }
        """.trimIndent())
        check(main) { _, _, _, diagnostics ->
            assertEquals(listOf("Type `string` has no member `undefinedMember`"),
                diagnostics.filter { it.severity == DiagnosticSeverity.Error }.map { it.message })
        }
    }

    @Test fun `text members resolve and expose documentation inside interpolation`() {
        val main = project().resolve("src/main/mcfpp/main.mcfpp")
        val tripleQuote = "\"\"\""
        main.writeText("""
            func label(name: string, points: int): text {
                return "${'$'}{Text.of(name).color("gold").bold()} + ${'$'}{Text.of(points).color("green")}"
                    .hover(Text.of("help"))
            }
            func main() {
                print("key: ${'$'}{Text.keybind("key.jump")}")
                print("escaped: \${'$'}{Text.ignoredMember()}")
                print(${tripleQuote}line
                    ${'$'}{Text.of("outer (").hover("${'$'}{Text.of("inner )")}").bold()}
                ${tripleQuote})
                print("${'$'}{Text.of("invalid").missingTextMember()}")
            }
        """.trimIndent())
        check(main) { server, uri, source, diagnostics ->
            assertEquals(listOf("Type `text` has no member `missingTextMember`"),
                diagnostics.filter { it.severity == DiagnosticSeverity.Error }.map { it.message })
            val service = server.textDocumentService
            val document = TextDocumentIdentifier(uri)
            fun at(marker: String) = offsetToPosition(source, source.indexOf(marker).also { assertTrue(it >= 0) } + marker.length)

            val of = service.hover(HoverParams(document, at("+ ${'$'}{Text.o"))).get()
            assertContains(of.contents.right.value, "十进制文本")
            val color = service.hover(HoverParams(document, at(".col"))).get()
            assertContains(color.contents.right.value, "#RRGGBB")
            val signature = assertNotNull(service.signatureHelp(SignatureHelpParams(document, at(".color(\"go"))).get())
            assertTrue(signature.signatures.any { it.label.contains("string") })
            val completion = service.completion(CompletionParams(document, at("Text.of(name)."))).get()
            assertTrue(completion.left.any { it.label == "color" })
        }
    }

    private fun checkTestCalls(file: Path) = check(file) { server, uri, source, diagnostics ->
        assertEquals(emptyList(), diagnostics.filter { it.severity == DiagnosticSeverity.Error }.map { it.message })
        for (name in listOf("sumTo", "factorial", "award", "half")) {
            val line = source.lines().indexOfFirst { "$name(" in it }
            val position = Position(line, source.lines()[line].indexOf("$name(") + 1)
            val targets = server.textDocumentService.definition(DefinitionParams(TextDocumentIdentifier(uri), position)).get().left
            assertEquals(1, targets.size, "Definition of $name")
            assertTrue(targets.single().uri.endsWith("/src/main/mcfpp/main.mcfpp"), targets.toString())
        }
    }

    @Test fun `invalid range bounds and argument types still report errors`() {
        val main = project().resolve("src/main/mcfpp/main.mcfpp")
        main.writeText(main.readText() + "\nfunc invalid() {\nfor (value : 1..missingLimit) {}\nhalf(\"wrong\")\n}\n")
        check(main) { _, _, _, diagnostics ->
            assertTrue(diagnostics.any { it.message == "Undefined symbol `missingLimit`" }, diagnostics.toString())
            assertTrue(diagnostics.any { "expected `float`, found `string`" in it.message }, diagnostics.toString())
        }
    }

    @Test fun `unknown named arguments point at the name and list the declared parameters`() {
        val main = project().resolve("src/main/mcfpp/main.mcfpp")
        main.writeText("""
            func target(value: int) {}
            func example() {
                target(typo = 1)
                target(value = "bad")
                target(2)
            }
        """.trimIndent())
        check(main) { server, uri, source, diagnostics ->
            val unknown = diagnostics.single { it.code?.left == top.mcfpp.language.ReferenceDiagnostics.UNKNOWN_ARGUMENT }
            assertEquals("Unknown argument `typo` for `target`. Available parameters: `value`.", unknown.message)
            val start = source.indexOf("typo")
            assertEquals(offsetToPosition(source, start), unknown.range.start)
            assertEquals(offsetToPosition(source, start + "typo".length), unknown.range.end)
            assertTrue(diagnostics.any {
                "at parameter `value` (expected `int`, found `string`)" in it.message &&
                    !top.mcfpp.language.ReferenceDiagnostics.isUnresolved(it.code?.left)
            }, diagnostics.toString())
            val hints = server.textDocumentService.inlayHint(
                InlayHintParams(TextDocumentIdentifier(uri), Range(Position(0, 0), Position(source.lines().size, 0)))
            ).get().filter { it.kind == InlayHintKind.Parameter }
            val positional = hints.single()
            assertEquals("value:", positional.label.left)
            assertEquals(offsetToPosition(source, source.indexOf("target(2)") + "target(".length), positional.position)
        }
    }
}
