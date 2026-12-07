package top.mcfpp.lsp

import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class MCFPPNbtAddressEditorTest {
    @Test fun `expected result completes generic types and block and storage chains expose fields`(@TempDir root: Path) {
        val source = """
            import mcfpp.minecraft.resource:*
            data Schema { var count: int }
            func seed<T>(): T { return 7; }
            func identity<T>(input: T): T { return input; }
            context(frame: PosContext)
            func test(target: Storage) {
                var explicit = target.dat<Schema>().count;
                var bound = frame.block.dat<Schema>().count;
                var inferred: NBTView<Schema> = target.dat();
                var saved = inferred.count;
            }
        """.trimIndent()
        root.resolve("mcfpp.toml").writeText("schema=1\nname=\"result\"\nnamespace=\"result\"\nversion=\"26.3\"\n")
        val uri = root.resolve("src/main/mcfpp/result.mcfpp").toUri().toString()
        val index = MCFPPProjectIndex()
        index.setWorkspaceRoots(listOf(root.toUri().toString()))
        index.refresh(mapOf(uri to source))
        val analysis = MCFPPDocumentIndex.analyze(uri, source, "26.3")
        val workspace = MCFPPWorkspaceView(index) { mapOf(uri to analysis) }
        val checker = workspace.typeChecker(analysis)
        val offset = source.indexOf("var explicit")
        assertEquals("int", checker.expressionType("seed()", offset, "int"))
        assertEquals("string", checker.expressionType("identity(\"input\")", offset, "int"))
        assertEquals("NBTView<Schema>", checker.expressionType("target.dat<Schema>()", offset))
        assertEquals("NBTView<Schema>", checker.expressionType("frame.block.dat<Schema>()", offset))
        val diagnostics = MCFPPDiagnosticsAndTokensHandler(workspace).collectDiagnostics(analysis)
        assertFalse(diagnostics.any { it.severity == DiagnosticSeverity.Error }, diagnostics.toString())
        for (name in listOf("explicit", "bound", "saved")) {
            assertEquals("NBTRef<int>", checker.declarationType(analysis.symbols.single { it.name == name }), name)
        }
    }

    @Test
    fun `saved view uses schema fields and preserves escaped identifier ranges`() {
        val source = """
            data Schema {
                var `minecraft:custom-name`: list<int>;
                var readonly: int { get }
            }
            func use(view: NBTView<Schema>) {
                var saved = view.`minecraft:custom-name`;
                var selected = saved[0];
                var nested = saved.view<Schema>();
                var dynamicPath = view.path<int>("value");
                selected.tryRead { value ->
                    var snapshot = value;
                }
            }
        """.trimIndent()
        val analysis = MCFPPDocumentIndex.analyze("file:///address.mcfpp", source)
        val workspace = MCFPPWorkspaceView(MCFPPProjectIndex()) { mapOf(analysis.uri to analysis) }
        val members = workspace.memberSymbolsForType(analysis, "NBTView<Schema>")
        val field = members.single { it.name == "minecraft:custom-name" }
        assertEquals("NBTRef<list<int>>", field.typeName)
        assertFalse(members.any { it.name == "readonly" })
        val position = Position(5, source.lines()[5].indexOf("custom"))
        assertEquals("minecraft:custom-name", analysis.wordAt(position))
        assertEquals("view", analysis.receiverBefore(position))
        val checker = workspace.typeChecker(analysis)
        fun inferred(name: String) = checker.declarationType(analysis.symbols.single { it.name == name })
        assertEquals("NBTRef<int>", inferred("selected"))
        assertEquals("NBTView<Schema>", inferred("nested"))
        assertEquals("NBTRef<int>", inferred("dynamicPath"))
        assertEquals("int", inferred("value"))
        val rename = MCFPPHierarchyAndRefactorHandler(workspace).rename(
            RenameParams(TextDocumentIdentifier(analysis.uri), position, "data"), analysis)
        val edits = rename.changes.getValue(analysis.uri)
        assertEquals(2, edits.size)
        edits.forEach { edit ->
            assertEquals("`data`", edit.newText)
            assertEquals("`minecraft:custom-name`", source.lines()[edit.range.start.line]
                .substring(edit.range.start.character, edit.range.end.character))
        }
    }

    @Test
    fun `completion follows the current target library`(@TempDir root: Path) {
        val config = root.resolve("mcfpp.json")
        fun configure(version: String) = config.writeText("""{"version":"$version"}""")
        val uri = root.resolve("address.mcfpp").toUri().toString()
        val source = """
            entity NamedZombie: Zombie {}
            context(ctx: EntityContext)
            func read(target: entity, zombie: Zombie, custom: EntityRef<NamedZombie>) {
                var air = target.dat().Air;
                var executorAir = ctx.executor.dat().Air;
                var health = zombie.dat().Health;
                var customHealth = custom.dat().Health;
            }
            func readBound(zombie: EntityRef<Zombie>) {
                zombie.withEntityCtx { ctx ->
                    var hp: NBTRef<float> = ctx.executor.dat().Health
                }
            }
        """.trimIndent()
        val index = MCFPPProjectIndex()
        index.setWorkspaceRoots(listOf(root.toUri().toString()))
        val analysis = MCFPPDocumentIndex.analyze(uri, source)
        val workspace = MCFPPWorkspaceView(index) { mapOf(uri to analysis) }
        val handler = MCFPPCompletionHandler(workspace)
        fun fieldsAt(line: Int): Map<String, String?> {
            val position = Position(line, source.lines()[line].indexOf(".dat().") + ".dat().".length)
            return handler.completion(CompletionParams(TextDocumentIdentifier(uri), position), analysis)
                .left.associate { it.label to it.detail }
        }
        fun completions(version: String): Map<String, String?> {
            configure(version)
            index.refresh(mapOf(uri to source))
            workspace.invalidateWorkspaceSymbolCache()
            assertEquals(version, index.targetVersionForUri(uri))
            return fieldsAt(3).filterKeys { it in setOf("Air", "UUID", "Motion", "FallDistance", "fall_distance", "data") }
        }
        val common = mapOf("Air" to "NBTRef<short>", "UUID" to "NBTRef<IntArray>", "Motion" to "NBTRef<list<double>>")
        assertEquals(common + ("FallDistance" to "NBTRef<float>"), completions("1.21.4"))
        assertEquals(common + mapOf("fall_distance" to "NBTRef<double>", "data" to "NBTRef<nbt>"), completions("1.21.8"))
        assertEquals("NBTRef<short>", fieldsAt(4)["Air"])
        assertEquals("NBTRef<float>", fieldsAt(5)["Health"])
        assertEquals("NBTRef<float>", fieldsAt(6)["Health"])
        assertEquals("NBTRef<float>", fieldsAt(10)["Health"])
        val diagnostics = MCFPPDiagnosticsAndTokensHandler(workspace).collectDiagnostics(analysis)
        assertFalse(diagnostics.any { it.range.start.line == 10 }, diagnostics.toString())
        val incompleteSource = source.replace("ctx.executor.dat().Health", "ctx.executor.dat().")
        val incomplete = MCFPPDocumentIndex.analyze(uri, incompleteSource)
        val incompletePosition = Position(10, incompleteSource.lines()[10].length)
        val completion = handler.completion(CompletionParams(TextDocumentIdentifier(uri), incompletePosition), incomplete)
        assertEquals("NBTRef<float>", completion.left.single { it.label == "Health" }.detail)
        val field = workspace.memberSymbolsForType(analysis, "NBTView<mcfpp.minecraft.entity:EntityData>")
            .single { it.name == "Air" }
        val location = assertNotNull(MCFPPValueMembers.resolveDeclaration(field.location()))
        assertEquals("EntityData.mcfpp", location.uri.substringAfterLast('/'))
    }
}
