package top.mcfpp.lsp

import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.InlayHintKind
import org.eclipse.lsp4j.InlayHintParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MCFPPEntityPoolEditorTest {
    @Test fun predicateNarrowsAssignmentReceiver(@TempDir root: Path) {
        val uri = root.resolve("animation.mcfpp").toUri().toString()
        val source = """
            enum AnimType { Single = 0, Vector = 1 }
            data SingleAnim: AnimData { var kind: AnimType.Single; var start: float; var end: float; var delta: float }
            data AnimData { var kind: AnimType; var start: any?; var end: any }
            func isSingle(anim: AnimData): anim is SingleAnim { return anim.kind == AnimType.Single }
            func update(anim: AnimData) {
                if (isSingle(anim)) {
                    anim.delta = anim.start - anim.end
                }
                anim.delta = 0f
            }
        """.trimIndent()
        val index = MCFPPProjectIndex()
        index.refresh(mapOf(uri to source))
        val analysis = MCFPPDocumentIndex.analyze(uri, source, "26.3")
        val workspace = MCFPPWorkspaceView(index) { mapOf(uri to analysis) }
        val handler = MCFPPDiagnosticsAndTokensHandler(workspace)
        val errors = handler.collectDiagnostics(analysis)
            .filter { it.severity == DiagnosticSeverity.Error }
        assertEquals(listOf("Type `AnimData` has no member `delta`" to 8), errors.map { it.message to it.range.start.line })
        val assignment = analysis.referenceOccurrencesByName.getValue("delta").first()
        assertEquals("float", workspace.resolveReferenceOccurrence(analysis, assignment)?.typeName)
        var line = 0
        var column = 0
        val smartCasts = handler.semanticTokensFull(analysis).data.chunked(5).mapNotNull { token ->
            line += token[0]
            column = if (token[0] == 0) column + token[1] else token[1]
            Position(line, column).takeIf { token[3] == MCFPPSemanticTokenLegend.tokenTypes.indexOf("smartCast") }
        }
        assertTrue(Position(6, source.lines()[6].indexOf("anim.start")) in smartCasts, smartCasts.toString())
        assertTrue(smartCasts.none { it.line == 8 })
    }

    @Test fun predicateNarrowsInferredPoolStateMembers(@TempDir root: Path) {
        root.resolve("mcfpp.toml").writeText("schema=1\nnamespace=\"dio\"\nversion=\"26.3\"\n")
        val uri = root.resolve("src/main/mcfpp/animation.mcfpp").toUri().toString()
        val source = """
            namespace dio
            import mcfpp.minecraft.entity:PoolEntry
            data SingleAnim: AnimData { var end: float }
            data AnimData { var end: any }
            func isSingle(anim: AnimData): anim is SingleAnim { return true }
            func updateAnim(entry: PoolEntry<ItemDisplay, AnimData>) {
                var view = entry.state
                if (isSingle(view)) {
                    view.
                }
                view.
            }
        """.trimIndent()
        val index = MCFPPProjectIndex()
        index.setWorkspaceRoots(listOf(root.toUri().toString()))
        index.refresh(mapOf(uri to source))
        val analysis = MCFPPDocumentIndex.analyze(uri, source, "26.3")
        val workspace = MCFPPWorkspaceView(index) { mapOf(uri to analysis) }
        fun complete(after: Int) = MCFPPCompletionHandler(workspace).completion(
            CompletionParams(TextDocumentIdentifier(uri), offsetToPosition(source, after + "view.".length)), analysis
        ).left.single { it.label == "end" }.detail
        assertEquals("float", complete(source.indexOf("view.")))
        assertEquals("any", complete(source.lastIndexOf("view.")))
    }

    @Test fun predicatePreservesFieldsOfTheOriginalType(@TempDir root: Path) {
        val uri = root.resolve("animation.mcfpp").toUri().toString()
        val source = """
            data AnimValues { var end: any; var delta: any? }
            data StoredAnim: AnimValues { var duration: float }
            data QuatAnim: AnimValues { var end: float; var delta: Prepared? }
            data Prepared { func at(progress: float): float { return progress } }
            func isQuat(anim: AnimValues): anim is QuatAnim { return true }
            func update(anim: StoredAnim) {
                if (isQuat(anim)) {
                    var finalValue: nbt = anim.end
                    var value = anim.delta!!.at(anim.duration)
                }
            }
        """.trimIndent()
        val index = MCFPPProjectIndex()
        index.refresh(mapOf(uri to source))
        val analysis = MCFPPDocumentIndex.analyze(uri, source, "26.3")
        val workspace = MCFPPWorkspaceView(index) { mapOf(uri to analysis) }
        val errors = MCFPPDiagnosticsAndTokensHandler(workspace).collectDiagnostics(analysis)
            .filter { it.severity == DiagnosticSeverity.Error }
        assertEquals(emptyList(), errors.map { it.message })
    }

    @Test fun localParentsAndQualifiedGenericArgumentsResolveWithShortHints(@TempDir root: Path) {
        root.resolve("mcfpp.toml").writeText("schema=1\nnamespace=\"dio\"\nversion=\"26.3\"\n")
        val uri = root.resolve("src/main/mcfpp/animation.mcfpp").toUri().toString()
        val source = """
            namespace dio
            import mcfpp.minecraft.entity:entityPool
            const displays = entityPool<mcfpp.minecraft.entity:ItemDisplay, dio:AnimData>("qwq")
            data SingleAnim: AnimData {}
            data AnimData { var time: int = 0 }
        """.trimIndent()
        val index = MCFPPProjectIndex()
        index.setWorkspaceRoots(listOf(root.toUri().toString()))
        index.refresh(mapOf(uri to source))
        val analysis = MCFPPDocumentIndex.analyze(uri, source, "26.3")
        val workspace = MCFPPWorkspaceView(index) { mapOf(uri to analysis) }
        val diagnostics = MCFPPDiagnosticsAndTokensHandler(workspace).collectDiagnostics(analysis)
        assertTrue(diagnostics.none { it.severity == DiagnosticSeverity.Error }, diagnostics.joinToString("\n") { it.message })
        val document = TextDocumentIdentifier(uri)
        val parent = source.lines()[3].indexOf("AnimData")
        val destination = MCFPPNavigationHandler(workspace).definition(DefinitionParams(document, Position(3, parent)), analysis)
        assertEquals(4, destination.left.single().range.start.line)

        val hints = MCFPPHoverAndSignatureHandler(workspace).inlayHint(
            InlayHintParams(document, Range(Position(2, 0), Position(3, 0))), analysis)
        val pool = hints.single { it.kind == InlayHintKind.Type }
        assertEquals(": EntityPool<ItemDisplay, AnimData>", pool.label.left)
        assertTrue(pool.tooltip.left.startsWith("mcfpp.minecraft.entity:EntityPool<"))

        val ambiguous = MCFPPDocumentIndex.analyze(uri, source + "\ndata EntityPool {}", "26.3")
        val shadowed = MCFPPWorkspaceView(index) { mapOf(uri to ambiguous) }
        assertEquals(": mcfpp.minecraft.entity:EntityPool<ItemDisplay, AnimData>",
            MCFPPInferredTypeHints(shadowed, ambiguous).at(Position(2, 14),
                "mcfpp.minecraft.entity:EntityPool<ItemDisplay, dio:AnimData>").label.left)
    }

    @Test fun openPreviewDoesNotInterfereWithNarrowingOrStdlibNavigation(@TempDir root: Path) {
        root.resolve("mcfpp.toml").writeText("schema=1\nnamespace=\"dio\"\nversion=\"26.3\"\ntargetPath=\"build\"\n")
        val uri = root.resolve("src/main/mcfpp/animation.mcfpp").toUri().toString()
        val source = """
            namespace dio
            import mcfpp.math:QuatInterpolation
            data AnimationValues { var delta: any? }
            data StoredAnimation: AnimationValues { var duration: float }
            data QuatAnim: AnimationValues { var delta: QuatInterpolation? }
            func isQuat(anim: AnimationValues): anim is QuatAnim { return true }
            func update(anim: StoredAnimation) {
                if (isQuat(anim)) {
                    var value = anim.delta!!.at(anim.duration)
                }
            }
        """.trimIndent()
        val index = MCFPPProjectIndex()
        index.setWorkspaceRoots(listOf(root.toUri().toString()))
        val previewUri = root.resolve("build/tests/mcfpp/preview/sources/dio/animation.mcfpp").toUri().toString()
        index.refresh(mapOf(uri to source, previewUri to source))
        val analysis = MCFPPDocumentIndex.analyze(uri, source, "26.3")
        val preview = MCFPPDocumentIndex.analyze(previewUri, source, "26.3")
        val workspace = MCFPPWorkspaceView(index) { mapOf(uri to analysis, previewUri to preview) }
        val diagnostics = MCFPPDiagnosticsAndTokensHandler(workspace).collectDiagnostics(analysis)
        assertTrue(diagnostics.none { it.severity == DiagnosticSeverity.Error }, diagnostics.toString())
        val position = offsetToPosition(source, source.indexOf(".at(") + 1)
        val location = MCFPPNavigationHandler(workspace)
            .definition(DefinitionParams(TextDocumentIdentifier(uri), position), analysis).left.single()
        assertTrue(location.uri.endsWith("/math/Quat.mcfpp"), location.toString())
        val target = java.nio.file.Files.readAllLines(Path.of(java.net.URI(location.uri)))
        assertTrue(target[location.range.start.line].contains("func at("), location.toString())
    }

    @Test fun standardPoolDeclarationsRequireAnImportOrQualifier(@TempDir root: Path) {
        root.resolve("mcfpp.toml").writeText("schema=1\nnamespace=\"guard\"\nversion=\"26.3\"\n")
        val uri = root.resolve("src/main/mcfpp/guard.mcfpp").toUri().toString()
        val index = MCFPPProjectIndex()
        index.setWorkspaceRoots(listOf(root.toUri().toString()))
        val source = """
            const guards = entityPool<Zombie, State>("guard:guards")
            data State { var age: int = 0 }
            func check(pool: EntityPool<Zombie, State>) {}
        """.trimIndent()
        index.refresh(mapOf(uri to source))
        fun errors(text: String): List<String> {
            val document = MCFPPDocumentIndex.analyze(uri, text, "26.3")
            return MCFPPDiagnosticsAndTokensHandler(MCFPPWorkspaceView(index) { mapOf(uri to document) })
                .collectDiagnostics(document).filter { it.severity == DiagnosticSeverity.Error }.map { it.message }
        }
        assertContains(errors(source), "Undefined symbol `EntityPool`")
        assertContains(errors(source), "Undefined symbol `entityPool`")
        assertEquals(emptyList(), errors("import mcfpp.minecraft.entity:EntityPool\nimport mcfpp.minecraft.entity:entityPool\n$source"))
        assertEquals(emptyList(), errors("import mcfpp.minecraft.entity:* as pools\n" +
            source.replace("entityPool<", "pools:entityPool<").replace("EntityPool<", "pools:EntityPool<")))
        assertContains(errors("import mcfpp.minecraft.entity:* as pools\n$source"), "Undefined symbol `entityPool`")
    }

    @Test fun `pool methods and callback values resolve from the compiler catalogue`(@TempDir root: Path) {
        root.resolve("mcfpp.toml").writeText("schema=1\nnamespace=\"guard\"\nversion=\"26.3\"\n")
        val source = """
            import mcfpp.minecraft.entity:*
            const guards = entityPool<Zombie, GuardState>("guard:guards")
            const guardId = UUID("00000000-0000-0000-0000-000000000071")
            const guard = entityByUUID<Zombie>(guardId)
            data Combat { var decisions: int = 0 }
            data GuardState { var combat: Combat = Combat() }
            func run() {
                guards.init({ id: "minecraft:overworld" }, 0 100 0)
                var registration = guards.add(guard, { combat: { decisions: 0 } })
                var handle = registration.handle ?: return
                guards.withEntry(handle) { entry ->
                    entry.state.combat.decisions += 1
                    entry.withTarget { target -> target.addTag("guard.thought") }
                    var result = entry.queryTarget { actor -> return 3 }
                    var decisions: int = result.value ?: 0
                }
                guards.forEach { slot -> slot.state.combat.decisions += 1 }
                guards.forEach { it.state.combat.decisions += 1 }
                guards.remove(handle)
            }
        """.trimIndent()
        val uri = root.resolve("src/main/mcfpp/guard.mcfpp").toUri().toString()
        val index = MCFPPProjectIndex()
        index.setWorkspaceRoots(listOf(root.toUri().toString()))
        index.refresh(mapOf(uri to source))
        val analysis = MCFPPDocumentIndex.analyze(uri, source, "26.3")
        val workspace = MCFPPWorkspaceView(index) { mapOf(uri to analysis) }
        val typeChecker = workspace.typeChecker(analysis)
        assertEquals("EntityRef<Zombie>", typeChecker.declarationType(analysis.symbols.single { it.name == "guard" }))
        val declaration = analysis.symbols.single { it.name == "guards" }
        val pool = requireNotNull(typeChecker.declarationType(declaration))
        val methods = workspace.memberSymbolsForType(analysis, pool)
        assertEquals(2, methods.count { it.name == "add" }, "Type $pool has members ${methods.map { it.name }}. " +
            "Catalogue: ${MCFPPValueMembers.members("mcfpp.minecraft.entity:EntityPool<Zombie, GuardState>").map { it.name }}. " +
            "Visible types: ${workspace.visibleGlobalSymbolsForDocument(analysis).filter { it.name == "EntityPool" }.map { it.namespaceName to it.kind }}")
        for (name in listOf("init", "forEach", "withEntry", "remove")) assertContains(methods.map { it.name }, name)
        val entry = analysis.symbols.single { it.name == "entry" }
        assertTrue(typeChecker.declarationType(entry)?.contains("PoolEntry<Zombie, GuardState>") == true)
        val target = analysis.symbols.single { it.name == "target" }
        assertEquals("EntityRef<Zombie>", typeChecker.declarationType(target))
        val result = analysis.symbols.single { it.name == "result" }
        assertTrue(typeChecker.declarationType(result)?.endsWith(":PoolQuery<int>") == true, typeChecker.declarationType(result))
        val completion = MCFPPCompletionHandler(workspace)
        fun completeAfter(prefix: String) = completion.completion(
            CompletionParams(TextDocumentIdentifier(uri), offsetToPosition(source, source.indexOf(prefix) + prefix.length)), analysis
        ).left.map { it.label }
        assertContains(completeAfter("guards."), "withEntry")
        assertContains(completeAfter("entry.state.combat."), "decisions")
        val navigation = MCFPPNavigationHandler(workspace)
        for ((call, file) in listOf("guards.init" to "EntityPoolData.kt", "guards.withEntry" to "PoolCallbacks.kt")) {
            val position = offsetToPosition(source, source.indexOf(call) + "guards.".length + 1)
            val destination = navigation.definition(DefinitionParams(TextDocumentIdentifier(uri), position), analysis).left
            assertTrue(destination.singleOrNull()?.uri?.endsWith(file) == true, destination.toString())
        }
        val errors = MCFPPDiagnosticsAndTokensHandler(workspace).collectDiagnostics(analysis)
            .filter { it.severity == DiagnosticSeverity.Error }
        assertTrue(errors.isEmpty(), errors.joinToString("\n") { "${it.range.start.line + 1}: ${it.message}" })

        val invalid = MCFPPDocumentIndex.analyze(uri, source.replace("guards.remove(handle)", """
            guards.init("wrong", 0 100 0)
            guards.add(guard, 1)
            guards.withEntry(1) { entry -> entry.remove() }
            guards.forEach { first, second -> first.remove() }
            guards.forEach { entry: int -> }
            guards.forEach { entry -> entry.queryTarget { actor -> var x = 1 } }
        """.trimIndent()), "26.3")
        val messages = MCFPPDiagnosticsAndTokensHandler(MCFPPWorkspaceView(index) { mapOf(uri to invalid) })
            .collectDiagnostics(invalid).map { it.message }
        for (part in listOf("mismatch for `init`", "mismatch for `add`", "mismatch for `withEntry`",
            "expects an inline callback with 1 parameters", "to callback parameter `entry`, found `int`",
            "`queryTarget` requires the callback to return a value")) {
            assertTrue(messages.any { part in it }, messages.joinToString("\n"))
        }
    }
}
