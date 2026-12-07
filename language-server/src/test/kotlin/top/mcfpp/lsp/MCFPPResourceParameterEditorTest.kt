package top.mcfpp.lsp

import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.SignatureHelpParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MCFPPResourceParameterEditorTest {
    @TempDir lateinit var root: Path

    @Test fun `resource annotation completes and displays its signature while the declaration is incomplete`() {
        val uri = root.resolve("main.mcfpp").toUri().toString()
        val document = TextDocumentIdentifier(uri)
        val workspace = MCFPPWorkspaceView(MCFPPProjectIndex()) { emptyMap() }
        val completion = MCFPPCompletionHandler(workspace)
        val hints = MCFPPHoverAndSignatureHandler(workspace)
        fun analyze(source: String): Pair<MCFPPDocumentAnalysis, Position> {
            val text = source.removePrefix("|").replace("|", "")
            return MCFPPDocumentIndex.analyze(uri, text, "26.3") to offsetToPosition(text, source.indexOf('|'))
        }
        fun completions(source: String) = analyze(source).let { (analysis, position) ->
            completion.completion(CompletionParams(document, position), analysis).left
        }

        val name = completions("func use(first: list<list<int>>,\n    @|id: string) {}").single()
        assertEquals("@Resource", name.label)
        assertEquals("@Resource(\"\${1}\") \$0", name.textEdit.left.newText)
        assertEquals(name.textEdit.left.range.start, name.textEdit.left.range.end.let { Position(it.line, it.character - 1) })
        assertEquals("@Resource", completions("func use(@Re|source(\"effect\") id: string) {}").single().textEdit.left.newText)
        assertTrue(completions("func use(@Resource(\"ef|").any { it.label == "effect" && it.textEdit.left.newText == "effect" })
        assertTrue(completions("func use(@Resource(|").any { it.label == "effect" && it.textEdit.left.newText == "\"effect\"" })
        assertTrue(completions("func use() { check(@|) }").none { it.label == "@Resource" })
        assertTrue(completions("func use(x: string = \"@|\") {}").none { it.label == "@Resource" })
        assertTrue(completions("func use<@|>() {}").none { it.label == "@Resource" })

        val (unfinished, argument) = analyze("func use(@Resource(|")
        val signature = assertNotNull(hints.signatureHelp(SignatureHelpParams(document, argument), unfinished)).signatures.single()
        assertEquals("@Resource(kind: string)", signature.label)
        assertEquals("kind: string", signature.parameters.single().label.left)
        val (complete, annotation) = analyze("func use(@Res|ource(\"effect\") id: string) {}")
        assertTrue(assertNotNull(hints.hover(HoverParams(document, annotation), complete)).contents.right.value.contains(signature.label))
    }

    @Test fun `annotated calls complete warn and navigate in the selected pack and registry`() {
        root.resolve("mcfpp.toml").writeText("""
            schema = 1
            namespace = "demo"
            version = "26.1"
            stdLib = false
            dataPath = "pack/data"
        """.trimIndent())
        val predicate = root.resolve("pack/data/demo/predicate/check.json")
        predicate.parent.createDirectories()
        predicate.writeText("{}")
        val advancement = root.resolve("pack/data/demo/advancement/other.json")
        advancement.parent.createDirectories()
        advancement.writeText("{}")

        val source = """
            namespace demo
            func check(@Resource("predicate") id: string) {}
            func effect(@Resource("effect") id: string) {}
            func plain(id: string) {}
            func overloaded(id: string, value: int) {}
            func overloaded(@Resource("predicate") id: string, value: bool) {}
            func main() {
                check("demo:check")
                check("demo:other")
                check("bad ID")
                effect("minecraft:speed")
                effect("minecraft:no_such_effect")
                plain("demo:unknown")
                overloaded("demo:ordinary_string", 1)
                overloaded("demo:checked_string", true)
            }
        """.trimIndent()
        val uri = root.resolve("src/main/mcfpp/main.mcfpp").toUri().toString()
        val analysis = MCFPPDocumentIndex.analyze(uri, source, "26.1")
        val index = MCFPPProjectIndex().apply {
            setWorkspaceRoots(listOf(root.toUri().toString()))
            refresh(mapOf(uri to source))
        }
        val workspace = MCFPPWorkspaceView(index) { mapOf(uri to analysis) }
        val diagnostics = MCFPPDiagnosticsAndTokensHandler(workspace)
        val completion = MCFPPCompletionHandler(workspace)
        val navigation = MCFPPNavigationHandler(workspace)
        fun position(needle: String, advance: Int = needle.length): Position =
            offsetToPosition(source, source.indexOf(needle).also { assertTrue(it >= 0) } + advance)

        val warnings = diagnostics.collectDiagnostics(analysis).filter { it.code?.left == "mcfpp.resource" }
        assertEquals(setOf("demo:other", "bad ID", "minecraft:no_such_effect", "demo:checked_string"),
            warnings.map { source.lines()[it.range.start.line].substring(it.range.start.character, it.range.end.character) }.toSet())
        assertTrue(warnings.all { it.severity == DiagnosticSeverity.Warning })

        val document = TextDocumentIdentifier(uri)
        val jump = navigation.definition(DefinitionParams(document, position("demo:check", 6)), analysis, true).right.single()
        assertEquals(predicate.toUri().toString(), jump.targetUri)

        val dataItems = completion.completion(CompletionParams(document, position("demo:check", 6)), analysis).left
        assertEquals(listOf("demo:check"), dataItems.map { it.label })
        assertEquals(jump.originSelectionRange, dataItems.single().textEdit.left.range)
        val effectItems = completion.completion(CompletionParams(document, position("minecraft:speed", 13)), analysis).left
        assertTrue(effectItems.any { it.label == "minecraft:speed" })

        val unfinished = source.substringBeforeLast("}") + "    effect(\"spe"
        val unfinishedAnalysis = MCFPPDocumentIndex.analyze(uri, unfinished, "26.1")
        val unfinishedCompletion = completion.completion(
            CompletionParams(document, offsetToPosition(unfinished, unfinished.length)), unfinishedAnalysis).left
        assertTrue(unfinishedCompletion.any { it.label == "minecraft:speed" })

        predicate.deleteExisting()
        index.refresh(mapOf(uri to source))
        assertTrue(navigation.definition(DefinitionParams(document, position("demo:check", 6)), analysis).left.isEmpty())
        assertTrue(diagnostics.collectDiagnostics(analysis).any { it.message.contains("demo:check") })
    }

    @Test fun `annotated arguments navigate to active archives and refresh when the archive changes`() {
        root.resolve("mcfpp.toml").writeText("""
            schema = 1
            namespace = "demo"
            version = "26.3"
            stdLib = false
            [[packs]]
            id = "external"
            kind = "datapack"
            path = "pack.zip"
            bundle = false
        """.trimIndent())
        val zip = root.resolve("pack.zip")
        fun archive(id: String) = ZipOutputStream(Files.newOutputStream(zip)).use { out ->
            for ((name, text) in mapOf(
                "pack.mcmeta" to """{"pack":{"min_format":[121,0],"max_format":[121,0]},"overlays":{"entries":[{"directory":"active","min_format":[121,0],"max_format":[121,0]}]}}""",
                "active/data/vendor/function/$id.mcfunction" to "say $id"
            )) {
                out.putNextEntry(ZipEntry(name))
                out.write(text.encodeToByteArray())
                out.closeEntry()
            }
        }
        archive("test")
        val source = """func use(@Resource("function") id: string) {}
            |func main() { use("vendor:test") }
        """.trimMargin()
        val uri = root.resolve("src/main/mcfpp/main.mcfpp").toUri().toString()
        val analysis = MCFPPDocumentIndex.analyze(uri, source, "26.3")
        val index = MCFPPProjectIndex().apply {
            setWorkspaceRoots(listOf(root.toUri().toString()))
            refresh(mapOf(uri to source))
        }
        val workspace = MCFPPWorkspaceView(index) { mapOf(uri to analysis) }
        val document = TextDocumentIdentifier(uri)
        val position = offsetToPosition(source, source.indexOf("vendor:test") + "vendor:".length)
        val handler = MCFPPNavigationHandler(workspace)
        val completion = MCFPPCompletionHandler(workspace)
        val definition = DefinitionParams(document, position)
        val target = Path.of(java.net.URI.create(handler.definition(definition, analysis, true).right.single().targetUri))
        assertEquals("say test", Files.readString(target))
        assertTrue(target.startsWith(root.resolve(".mcfpp/pack-sources")))
        assertTrue(completion.completion(CompletionParams(document, position), analysis).left.any { it.label == "vendor:test" })

        archive("updated")
        assertTrue(index.isRelevantWorkspaceChange(zip.toUri().toString()))
        index.refresh(mapOf(uri to source))
        assertTrue(handler.definition(definition, analysis, true).left.isEmpty())
        assertTrue(completion.completion(CompletionParams(document, position), analysis).left.any { it.label == "vendor:updated" })
    }
}
