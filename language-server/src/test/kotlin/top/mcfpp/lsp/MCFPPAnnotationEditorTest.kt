package top.mcfpp.lsp

import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.SignatureHelpParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MCFPPAnnotationEditorTest {
    @TempDir lateinit var root: Path

    @Test fun `runnable entries use the resolved compiler annotation and function shape`() {
        root.resolve("mcfpp.toml").writeText("schema=1\nnamespace=\"demo\"\nversion=\"26.3\"\n")
        val uri = root.resolve("src/main/mcfpp/main.mcfpp").toUri().toString()
        val source = """
            import mcfpp.lang:Run as Launch

            @Launch
            func preview() {}
            func ordinary() {}
            @Launch
            func takesInput(input: int) {}
            @Launch
            @Launch
            func duplicate() {}
        """.trimIndent()
        val project = MCFPPProjectIndex().apply {
            setWorkspaceRoots(listOf(root.toUri().toString()))
            refresh(mapOf(uri to source))
        }
        val analysis = MCFPPDocumentIndex.analyze(uri, source, "26.3")
        val entries = MCFPPWorkspaceView(project) { mapOf(uri to analysis) }.annotations.runnables(analysis)
        val entry = entries.single()
        assertEquals("demo:preview", entry.id)
        assertEquals(3, entry.range.start.line)
        assertEquals(false, entry.test)
    }

    @Test fun `registered annotations share completion validation and navigation`() {
        root.resolve("mcfpp.toml").writeText("schema = 1\nnamespace = \"demo\"\n")
        root.resolve(".mcfpp").createDirectories()
        root.resolve(".mcfpp/annotations.json").writeText("""[
            {"namespace":"tools.checks","name":"Validate","targets":["NAMED_DATA"],
             "signatures":[[{"name":"message","type":"string"},{"name":"scope","type":"string"}]],"provider":"tools.Validator",
             "sourceFile":"tools/Validator.kt","sourceMember":"Validator"}
        ]""")
        val provider = root.resolve("src/main/kotlin/tools/Validator.kt")
        provider.parent.createDirectories()
        provider.writeText("package tools\nclass Validator\n")
        val uri = root.resolve("src/main/mcfpp/main.mcfpp").toUri().toString()
        val document = TextDocumentIdentifier(uri)
        val project = MCFPPProjectIndex().apply { setWorkspaceRoots(listOf(root.toUri().toString())); refresh(emptyMap()) }
        val workspace = MCFPPWorkspaceView(project) { emptyMap() }
        val completion = MCFPPCompletionHandler(workspace)
        val navigation = MCFPPNavigationHandler(workspace)
        val hints = MCFPPHoverAndSignatureHandler(workspace)
        fun marked(source: String) = source.indexOf('|').let { offset ->
            val text = source.removeRange(offset, offset + 1)
            MCFPPDocumentIndex.analyze(uri, text) to offsetToPosition(text, offset)
        }
        fun labels(source: String) = marked(source).let { (analysis, position) ->
            completion.completion(CompletionParams(document, position), analysis).left.map { it.label }.toSet()
        }

        val declarations = labels("@|\n")
        assertTrue(declarations.containsAll(listOf("@From", "@Load", "@ConcreteOnly")))
        assertTrue("@Resource" !in declarations && "@Test" !in declarations && "@Validate" !in declarations)
        assertTrue("@Test" in labels("import mcfpp.test:*\n@|\n"))
        val fields = labels("data Container {\n    @|\n}")
        assertTrue("@DataOnly" in fields && "@Resource" !in fields, fields.toString())
        assertEquals(setOf("@Resource"), labels("func inspect(@|id: string) {}"))
        assertTrue("@Check" in labels("import tools.checks:Validate as Check\n@Ch|\n"))

        val (signatureSource, signatureCaret) = marked("import tools.checks:Validate as Check\n@Check(\"server_name\", |\ndata Container {}")
        val help = assertNotNull(hints.signatureHelp(SignatureHelpParams(document, signatureCaret), signatureSource))
        assertEquals("@Check(message: string, scope: string)", help.signatures[help.activeSignature].label)
        assertEquals(1, help.activeParameter)

        val source = """
            namespace demo
            import tools.checks:Validate as Check
            @Check("ok", "local")
            data Verified {}
            @From(123)
            data BadProvider {}
            @Tick("extra")
            func ticked() {}
            @DataOnly
            func badPlacement() {}
            @Unknown
            func missing() {}
            func wrongParameter(@Resource("not a kind") id: string) {}
        """.trimIndent()
        val analysis = MCFPPDocumentIndex.analyze(uri, source)
        val diagnostics = workspace.annotations.diagnostics(analysis)
        assertEquals(5, diagnostics.size, diagnostics.joinToString("\n"))
        val unknown = diagnostics.single { "Unknown annotation '@Unknown'" in it.message }
        assertEquals(top.mcfpp.language.ReferenceDiagnostics.UNKNOWN_ANNOTATION, unknown.code.left)
        val start = source.indexOf("@Unknown") + 1
        assertEquals(offsetToPosition(source, start), unknown.range.start)
        assertEquals(offsetToPosition(source, start + "Unknown".length), unknown.range.end)
        assertTrue(diagnostics.any { "@DataOnly is not allowed" in it.message && it.code?.left == "mcfpp.annotation" })

        fun jump(name: String) = navigation.definition(DefinitionParams(document,
            offsetToPosition(source, source.indexOf(name) + 1)), analysis).left.single()
        assertEquals(provider.toUri().toString(), jump("@Check").uri)
        assertTrue(jump("@From").uri.endsWith("/From.kt"))
        assertTrue(jump("@Resource").uri.endsWith("/ResourceParameterSyntax.kt"))
    }
}
