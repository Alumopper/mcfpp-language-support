package top.mcfpp.lsp

import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.services.LanguageClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.writeText
import kotlin.test.*
import top.mcfpp.language.ContextBuiltins

class MCFPPContextEditorTest {
    @TempDir lateinit var root: Path
    private fun position(source: String, needle: String, after: String = needle): Position {
        val offset = source.indexOf(needle).also { assertTrue(it >= 0, needle) } + needle.indexOf(after) + after.length
        val prefix = source.substring(0, offset)
        return Position(prefix.count { it == '\n' }, prefix.substringAfterLast('\n').length)
    }
    private fun check(source: String, action: (org.eclipse.lsp4j.services.TextDocumentService, String, List<Diagnostic>) -> Unit) {
        root.resolve("mcfpp.toml").writeText("schema=1\nname=\"contexts\"\nnamespace=\"contexts\"\nversion=\"26.3\"\n")
        val uri = root.resolve("src/main/mcfpp/main.mcfpp").toUri().toString()
        val messages = LinkedBlockingQueue<PublishDiagnosticsParams>()
        val server = MCFPPLanguageServer()
        server.connect(object : LanguageClient {
            override fun telemetryEvent(value: Any?) {}
            override fun publishDiagnostics(value: PublishDiagnosticsParams) { if (value.uri == uri) messages.offer(value) }
            override fun showMessage(value: MessageParams) {}
            override fun showMessageRequest(value: ShowMessageRequestParams): CompletableFuture<MessageActionItem> = CompletableFuture.completedFuture(null)
            override fun logMessage(value: MessageParams) {}
        })
        server.initialize(InitializeParams().apply { rootUri = root.toUri().toString() }).get()
        try {
            val service = server.textDocumentService
            service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri, "mcfpp", 1, source)))
            action(service, uri, assertNotNull(messages.poll(30, TimeUnit.SECONDS)).diagnostics)
        } finally { server.shutdown().get() }
    }

    @Test fun `context hierarchy and component views match the compiler`() {
        for (actual in ContextBuiltins.TYPES) for (expected in ContextBuiltins.TYPES) {
            val a = assertNotNull(top.mcfpp.core.lang.context.ContextTypes.named(actual))
            val b = assertNotNull(top.mcfpp.core.lang.context.ContextTypes.named(expected))
            assertEquals(top.mcfpp.type.TypeRelations.isSubtype(a, b), ContextBuiltins.isSubtype(actual, expected), "$actual <: $expected")
        }
    }

    @Test fun `contexts infer callback types complete nominal members and navigate parameters`() {
        val source = """
            context(space: PosContext, actor: EntityContext)
            func probe() {
                var location = space.pos
                var executor = actor.executor
            }
            func main() {
                var target = @s
                target.withEntityCtx { actor ->
                    target.withPosCtx { space ->
                        probe()
                        probe(actor = actor, space = space)
                        context(space, actor) { probe(space = space, actor = actor) }
                        var inherited = space.rotation
                        space.onPassengers { passenger ->
                            var subject = passenger.executor
                        }
                    }
                }
            }
        """.trimIndent()
        check(source) { service, uri, diagnostics ->
            assertTrue(diagnostics.none { it.severity == DiagnosticSeverity.Error }, diagnostics.joinToString("\n") { "${it.range}: ${it.message}" })
            fun completions(needle: String, after: String) = service.completion(CompletionParams(TextDocumentIdentifier(uri), position(source, needle, after))).get()
                .let { it.left ?: it.right.items }.map { it.label }.toSet()
            val positionMembers = completions("space.pos", "space.")
            assertTrue(positionMembers.containsAll(listOf("pos", "dimension")), positionMembers.toString())
            assertFalse("executor" in positionMembers || "rotation" in positionMembers)
            assertTrue(completions("space.rotation", "space.").containsAll(listOf("pos", "executor", "rotation", "onPassengers")))
            assertTrue(completions("passenger.executor", "passenger.").containsAll(listOf("executor", "pos", "onVehicle")))
            val definition = service.definition(DefinitionParams(TextDocumentIdentifier(uri), position(source, "space.pos", "spac"))).get()
            assertEquals(Position(0, 8), definition.left.single().range.start)
            val help = service.signatureHelp(SignatureHelpParams(TextDocumentIdentifier(uri), position(source, "probe(actor = actor", "probe("))).get()
            assertTrue(help.signatures.any { "context(space: PosContext, actor: EntityContext)" in it.label }, help.toString())
            val named = service.definition(DefinitionParams(TextDocumentIdentifier(uri), position(source, "probe(actor = actor", "probe(act"))).get()
            assertEquals(Position(0, source.indexOf("actor: EntityContext")), named.left.single().range.start)
            val rename = service.rename(RenameParams(TextDocumentIdentifier(uri), Position(0, source.indexOf("actor: EntityContext") + 2), "executorContext")).get()
            assertEquals(4, rename.changes.getValue(uri).size, rename.toString())
        }
    }

    @Test fun `missing ambiguous wrong and unprovided contexts are diagnosed`() {
        val source = """
            context(space: PosContext) func probe() {}
            func main() {
                probe()
                withCurrentCtx { first ->
                    withCurrentCtx { second ->
                        context(first, second) { probe() }
                        probe(space = 1)
                    }
                }
            }
            func ordinary(space: PosContext) { probe() }
        """.trimIndent()
        check(source) { _, _, diagnostics ->
            assertTrue(diagnostics.count { "Missing context" in it.message } >= 2, diagnostics.toString())
            assertTrue(diagnostics.any { "Ambiguous context" in it.message }, diagnostics.toString())
            assertTrue(diagnostics.any { "requires `PosContext`" in it.message }, diagnostics.toString())
        }
    }

    @Test fun `untyped lambda parameters show their expected type at the name`() {
        val source = """
            func test(action: (EntityContext) -> void) {}
            func pair(action: (int, string) -> void) {}
            func main() {
                test { ctx -> print(ctx) }
                pair({ number, label -> print(number) })
                var local: (int) -> int = { value -> value }
                test { explicit: EntityContext -> print(explicit) }
                @s.withEntityCtx { actor -> print(actor) }
            }
        """.trimIndent()
        check(source) { service, uri, _ ->
            val hints = service.inlayHint(InlayHintParams(TextDocumentIdentifier(uri),
                Range(Position(3, 0), Position(8, 0)))).get().filter { it.kind == InlayHintKind.Type }
            val expected = mapOf(
                position(source, "ctx ->", "ctx") to ": EntityContext",
                position(source, "number, label", "number") to ": int",
                position(source, "label ->", "label") to ": string",
                position(source, "value ->", "value") to ": int",
                position(source, "actor ->", "actor") to ": EntityExecutionContext",
            )
            assertEquals(expected, hints.associate { it.position to it.label.left })
        }
    }

    @Test fun `passenger pool members support both callback forms and typed NBT addresses`() {
        val source = """
            import mcfpp.lang:*
            func main() {
                @e.distance(0..5).withEntityCtx { pool ->
                    var found: bool = pool.tryFirstPassenger({ probe ->
                        return !probe.executor.hasTag("busy")
                    }) { seat ->
                        const address = nbtEntityRef<IntArray>(seat.executor, "Thrower")
                        address.copyFrom(nbtStorageRef<IntArray>("pool:input", "uuid"))
                        address.copyFrom(seat.executor.dat().UUID)
                        address.remove()
                        return
                    }
                    pool.tryFirstPassenger({ it.executor.hasTag("busy") }, { other ->
                        other.executor.addTag("chosen")
                    })
                }
            }
        """.trimIndent()
        check(source) { service, uri, diagnostics ->
            assertTrue(diagnostics.none { it.severity == DiagnosticSeverity.Error }, diagnostics.joinToString("\n") { "${it.range}: ${it.message}" })
            fun completions(needle: String, after: String) = service.completion(
                CompletionParams(TextDocumentIdentifier(uri), position(source, needle, after))
            ).get().let { it.left ?: it.right.items }
            val first = completions("pool.tryFirstPassenger", "pool.").single { it.label == "tryFirstPassenger" }
            assertEquals(InsertTextFormat.Snippet, first.insertTextFormat)
            for (parameter in listOf("probe", "seat", "it", "other")) {
                val members = completions("$parameter.executor", "$parameter.").map { it.label }
                assertTrue("executor" in members && "onOrigin" in members, "$parameter $members")
            }
            val members = completions("address.copyFrom", "address.").map { it.label }
            assertTrue("copyFrom" in members && "remove" in members, members.toString())
            fun signature(needle: String, after: String) = service.signatureHelp(
                SignatureHelpParams(TextDocumentIdentifier(uri), position(source, needle, after))
            ).get().signatures.map { it.label }
            val firstSignature = signature("pool.tryFirstPassenger({ probe", "pool.tryFirstPassenger(")
            assertTrue(firstSignature.any { "predicate: (RelationContext) -> bool" in it && "action: (RelationContext) -> void" in it }, firstSignature.toString())
            val copySignature = signature("address.copyFrom(nbtStorageRef", "address.copyFrom(")
            assertTrue(copySignature.any { "source: NBTRef<IntArray>" in it }, copySignature.toString())
        }
    }

    @Test fun `first passenger distinguishes predicate and action results`() {
        val source = """
            func main() {
                @s.withEntityCtx { pool ->
                    pool.tryFirstPassenger({ probe -> return 1 }, { seat -> return true })
                    pool.tryFirstPassenger({ probe -> 1 }) { seat -> return }
                }
            }
        """.trimIndent()
        check(source) { _, _, diagnostics ->
            val errors = diagnostics.map { it.message }
            assertTrue(errors.any { "Return type mismatch: expected `bool`, found `int`" in it }, errors.toString())
            assertTrue("Void function cannot return a value" in errors, errors.toString())
            assertTrue(errors.any { "Condition must be `bool`, found `int`" in it }, errors.toString())
        }
    }

    @Test fun `narrow context members and escaping context returns are rejected`() {
        val source = """
            context(space: PosContext)
            func bad(): any { return space }
            context(space: PosContext)
            func view() { var illegal = space.executor }
            func legacy() { execute(pos = ~ ~ ~) {} }
        """.trimIndent()
        check(source) { _, _, diagnostics ->
            assertTrue(diagnostics.any { "cannot escape" in it.message }, diagnostics.toString())
            val member = diagnostics.single { "`executor`" in it.message }
            assertEquals("Context `PosContext` has no member `executor`", member.message)
            assertEquals(top.mcfpp.language.ReferenceDiagnostics.UNKNOWN_MEMBER, member.code.left)
            assertEquals(position(source, "executor", ""), member.range.start)
            assertEquals(position(source, "executor"), member.range.end)
            assertTrue(diagnostics.any { it.range.start.line == 4 && it.severity == DiagnosticSeverity.Error }, diagnostics.toString())
        }
    }

    @Test fun `function values retain context requirements`() {
        val source = """
            context(space: PosContext) func probe() {}
            func main() {
                var callback: context(PosContext) () -> void = probe
                callback()
                var alias = callback
                alias()
                withCurrentCtx { available -> callback() }
            }
        """.trimIndent()
        check(source) { _, _, diagnostics ->
            val errors = diagnostics.filter { it.severity == DiagnosticSeverity.Error }
            assertEquals(2, errors.size, errors.toString())
            assertTrue(errors.all { "Missing context `space: PosContext`" in it.message }, errors.toString())
        }
    }

    @Test fun `misspelled context arguments get one diagnostic at their name`() {
        val source = """
            context(space: PosContext) func probe() {}
            func main() {
                withCurrentCtx { provided -> probe(spcae = provided) }
            }
        """.trimIndent()
        check(source) { _, _, diagnostics ->
            val issue = diagnostics.filter { it.severity == DiagnosticSeverity.Error }.single()
            assertEquals(top.mcfpp.language.ReferenceDiagnostics.UNKNOWN_ARGUMENT, issue.code.left)
            assertEquals("Unknown argument `spcae` for `probe`. Available parameters: `space`.", issue.message)
            assertEquals(position(source, "spcae", ""), issue.range.start)
            assertEquals(position(source, "spcae"), issue.range.end)
        }
    }
}
