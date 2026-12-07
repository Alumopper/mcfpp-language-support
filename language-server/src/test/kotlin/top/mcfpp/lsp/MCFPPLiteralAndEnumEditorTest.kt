package top.mcfpp.lsp

import org.eclipse.lsp4j.*
import kotlin.test.*

class MCFPPLiteralAndEnumEditorTest {
    @Test fun sourceEnumsExposeMemberAndRuntimePayloadTypes() {
        val editor = Editor("""
            namespace demo
            const label = "second"
            data Payload { var title: string = "x" }
            enum Labels { first = "hi", second = label, implicit }
            enum Other { one }
            enum Mixed { count = 1, payload = Payload(), values = [1, 2], options = { key: 1 }, other = Other.one }
            func render(labels: Labels, mixed: Mixed, selected: demo:Labels.first) {
                var title: string = labels.data
                var count: int = Mixed.count.data
                var direct: string = Mixed.payload.data.title
                var size: int = labels.data.length()
            }
        """)
        assertEquals("string", editor.analysis.symbols.single { it.name == "Labels" }.enumDataType)
        assertEquals("(int | Payload | list<int> | dict<int> | Other)",
            editor.analysis.symbols.single { it.name == "Mixed" }.enumDataType)
        assertContains(editor.hover("Mixed.count.data"), "int")
        assertContains(editor.labels("labels.data."), "length")
        assertContains(editor.labels("Mixed.payload.data."), "title")
        val type = editor.at("selected: demo:Labels.first")
        val target = editor.navigation.definition(DefinitionParams(editor.document, type), editor.analysis).left.single()
        assertEquals(editor.analysis.symbols.single { it.name == "first" }.selectionRange, target.range)
        assertContains(editor.hover("selected: demo:Labels.first"), "Labels.first")
        val references = editor.navigation.references(ReferenceParams(editor.document, type, ReferenceContext(false)), editor.analysis)
        assertTrue(references.any { it.range.end == type }, references.toString())
        assertNoErrors(editor)
    }

    @Test fun singletonAndUnionContractsUseLiteralIdentity() {
        val editor = Editor("""
            enum Mode { idle, active }
            data Box<T> { var value: T }
            func check(words: ("a" | "b"), numbers: (1 | 2), mode: (Mode.idle | Mode.active), box: Box<("a" | "b")>, values: list<("a" | "b")>, ref: NBTRef<("a" | "b")>) {
                const label = "a"
                const folded = 1 + 1
                var first: "a" = label
                var number: 2 = folded
                var widened: ("a" | "b" | "c") = words
                var optional: ("a" | "b")? = null
                var escaped: "a\"b" = "a\"b"
                var negative: -1 = -1
                var byteValue: 1b = 1b
                var shortValue: 1s = 1s
                var longValue: 1L = 1L
                var floatValue: 1.5f = 1.5f
                var doubleValue: 1.5d = 1.5d
                var truth: true = true
                var size: int = words.length()
                var suffix: string = words + "!"
                var sum: int = numbers + 1
                var payload: string = mode.data
                var invalid: ("a" | "b") = "c"
                var mutable = "a"
                var invalidMutable: "a" = mutable
                var unknown: Mode.missing
            }
        """)
        val errors = editor.errors()
        for (name in listOf("invalid", "invalidMutable", "Mode.missing")) {
            assertTrue(errors.any { name in it.message }, errors.toString())
        }
        assertTrue(errors.none { error ->
            listOf("invalid", "invalidMutable", "Mode.missing").none { it in error.message }
        }, errors.toString())
    }

    @Test fun decimalValuesBindToMatchingLiteralContracts() {
        val editor = Editor("""
            typealias (-1.5 | 2.5d) as Decimal
            data Decimals { var amount: 1.5 }
            func choose(value: 2.5f): int { return 1 }
            func choose(value: 1.5d): string { return "double" }
            func choose(value: 1e100d): string { return "wide double" }
            func check() {
                var d: 1.5 = 1.5
                var d2: 1.5 = 1.5d
                var d3: 1.5d = 1.5
                var unionValue: Decimal = (-(1.5))
                var precise: 0.1d = 0.1
                var floatLiteral: 1.5f = 1.5
                var widened = 1.5
                var floatValue: float = widened
                var picked: string = choose(1.5)
                var pickedWide: string = choose(1e100)
                var record: Decimals = { amount: 1.5 }
                const saved = 1.5
                var bad: 1.5 = 1.5f
                var bad2: 1.5f = 1.5d
                var badPrimitive: double = 1.5f
                var badSaved: 1.5d = saved
                var badRounded: 0.10000000149011612d = 0.1
            }
        """)
        val errors = editor.errors()
        assertEquals(listOf("bad", "bad2", "badPrimitive", "badSaved", "badRounded"),
            errors.map { it.message.substringAfter("Type mismatch for `").substringBefore('`') }, errors.toString())
    }

    @Test fun completionsUseTypeAndValueContext() {
        val declarations = """
            enum Mode { idle, active }
            data Config { var mode: (Mode.idle | Mode.active) }
            func handle(value: (1 | 2)) {}
        """.trimIndent()
        assertEquals(setOf("idle", "active"), Editor("$declarations\nfunc run() { var x: Mode.§ }").caretLabels())
        val cases = mapOf(
            "var x: (\"a\" | \"b\") = §" to setOf("\"a\"", "\"b\""),
            "var x: \"a\" = §" to setOf("\"a\""),
            "handle(§)" to setOf("1", "2"),
            "cfg.mode = §" to setOf("Mode.idle", "Mode.active"),
            "if (x == §) {}" to setOf("\"a\"", "\"b\""),
        )
        for ((use, expected) in cases) {
            val editor = Editor("$declarations\nfunc run(cfg: Config, x: (\"a\" | \"b\")) { $use }")
            assertTrue(editor.caretLabels().containsAll(expected), "$use: ${editor.caretLabels()}")
        }
    }

    @Test fun controlFlowAndOverloadsUseNarrowedReads() {
        val editor = Editor("""
            enum Mode { idle, active }
            func handle(value: string): int { return 1 }
            func handle(value: ("a" | "b")): int { return 2 }
            func handle(value: "a"): int { return 3 }
            func run(x: ("a" | "b" | "c"), m: Mode) {
                if ("a" == x && m == Mode.active) {
                    var exact: "a" = x
                    var active: Mode.active = m
                    handle(x)
                } else if (!(x != "b")) {
                    var exactB: "b" = x
                }
                if (x == "a" || x == "b") { var either: ("a" | "b") = x }
                if (x != "b") { return }
                var remaining: "b" = x
                var local: ("a" | "b") = x
                if (local == "a") {
                    local = "b"
                    var invalidated: "a" = local
                }
            }
        """)
        assertContains(editor.hover("var exact: \"a\" = x"), "`\"a\"`")
        assertContains(editor.hover("var remaining: \"b\" = x"), "`\"b\"`")
        val signature = MCFPPHoverAndSignatureHandler(editor.workspace).signatureHelp(
            SignatureHelpParams(editor.document, editor.at("handle(x")), editor.analysis)
        assertContains(assertNotNull(signature).let { it.signatures[it.activeSignature].label }, "value: \"a\"")
        val errors = editor.errors()
        assertTrue(errors.isNotEmpty() && errors.all { "invalidated" in it.message }, errors.toString())
    }

    @Test fun predicatesNarrowBranchesAndFilterResultsInEditor() {
        val editor = Editor("""
            namespace predicates
            data A { var kind: "a"; var alpha: int }
            data B { var kind: "b"; var beta: int }
            data Packet { var value: A }
            func unwrap<T>(packet: { value: T }): T { return packet.value }
            func written(x: (A | B)): x is A { return x.kind == "a" }
            func inferred(x: (A | B)): bool { return x.kind == "a" }
            func test(x: (A | B), input: list<(A | B)>, packet: Packet): int {
                var nested = unwrap(packet)
                var filtered = input.filter(inferred)
                var inlineResult = input.filter { it.kind == "a" }
                if (written(x)) {
                    return x.alpha + nested.alpha + filtered[0].alpha + inlineResult[0].alpha
                }
                return x.beta
            }
        """)
        assertContains(editor.hover("func written"), "x is A")
        assertContains(editor.hover("func inferred"), "x is A")
        assertContains(editor.hover("var nested"), "`predicates:A`")
        assertContains(editor.hover("var filtered"), "list<A>")
        assertContains(editor.hover("var inlineResult"), "list<A>")
        assertContains(editor.labels("return x."), "beta")
        assertContains(editor.labels("return x.alpha + nested."), "alpha")
        assertContains(editor.labels(" + filtered[0]."), "alpha")
        assertContains(editor.labels(" + inlineResult[0]."), "alpha")
        assertNoErrors(editor)
    }

    @Test fun predicateAcceptsInheritedEnumFieldWithInferredType() {
        val editor = Editor("""
            namespace dio
            enum AnimType { single = "single", vector2 = "vec2" }
            data SingleAnim: AnimData {
                var type = AnimType.single
                var start: float
            }
            func isSingle(anim: AnimData): anim is SingleAnim {
                return anim.type == AnimType.single
            }
            data AnimData { var type: AnimType; var time: int }
            func duration(anim: AnimData): float {
                if (isSingle(anim)) { return anim.start }
                return 0.0f
            }
            data InvalidAnim: AnimData { const type = AnimType.vector2 }
        """)
        assertContains(editor.labels("return anim."), "start")
        val error = editor.errors().single()
        assertContains(error.message, "Inherited field 'type' must remain var")
        assertEquals(editor.at("const "), error.range.start)
    }

    @Test fun invalidPredicateContractsAreReported() {
        val editor = Editor("""
            func wrongSubject(x: int): y is int { return true }
            func wrongTarget(x: int): x is float { return true }
            func wrongReturn(x: int): x is int { return 1 }
        """)
        val errors = editor.errors().map { it.message }
        assertTrue(errors.any { "ordinary parameter" in it }, errors.toString())
        assertTrue(errors.any { "must be a subtype" in it }, errors.toString())
        assertTrue(errors.any { "bool" in it && "int" in it }, errors.toString())
    }

    @Test fun parentCompletionOffersOnlyEligibleTemplatesAfterColonAndComma() {
        for (slot in listOf("§", "ParentOne, §", "ParentOne, demo:§", "ParentOne,\n    §")) {
            val editor = Editor("""
                namespace demo
                data ParentOne {}
                abstract data ParentTwo {}
                final data Sealed {}
                enum Mode { first }
                data Child<T>: $slot {}
            """)
            val candidates = editor.caretLabels()
            assertContains(candidates, "ParentTwo")
            assertTrue(candidates.none { it in setOf("Mode", "Sealed", "Child", "int") }, candidates.toString())
        }
    }

    @Test fun invalidTemplateParentsReportTheInheritanceEdge() {
        val editor = Editor("""
            namespace demo
            final data Sealed {}
            enum Mode { first }
            data Closed: Sealed {}
            data Unknown: Missing {}
            data WrongKind: Mode {}
            data One: Two {}
            data Two: One {}
            data Parent {}
            data Repeated: Parent, Parent {}
        """)
        val errors = editor.errors()
        assertTrue(errors.any { "final template 'Sealed'" in it.message && it.range.end == editor.at("Closed: Sealed") })
        assertTrue(errors.any { "does not name a visible template" in it.message && it.range.end == editor.at("Unknown: Missing") })
        assertEquals(1, errors.count { it.range.end == editor.at("Unknown: Missing") })
        assertTrue(errors.any { "is not a template" in it.message && it.range.end == editor.at("WrongKind: Mode") })
        assertTrue(errors.any { "Cyclic inheritance" in it.message && it.range.end == editor.at("One: Two") })
        assertTrue(errors.any { "listed more than once" in it.message && it.range.end == editor.at("Repeated: Parent, Parent") })
    }

    @Test fun libraryRoundtripRetainsLiteralAndEnumTypes() = assertLiteralLibraryRoundtrip()

    private fun assertNoErrors(editor: Editor) = assertTrue(editor.errors().isEmpty(), editor.errors().toString())

    private class Editor(source: String) {
        private val caret = source.trimIndent().indexOf('§')
        private val text = source.trimIndent().replace("§", "")
        val document = TextDocumentIdentifier("file:///literal-and-enum-editor.mcfpp")
        val analysis = MCFPPDocumentIndex.analyze(document.uri, text)
        val workspace = MCFPPWorkspaceView(MCFPPProjectIndex()) { mapOf(document.uri to analysis) }
        val navigation = MCFPPNavigationHandler(workspace)
        fun at(marker: String): Position {
            val offset = text.lastIndexOf(marker)
            check(offset >= 0) { marker }
            return offsetToPosition(text, offset + marker.length)
        }
        fun hover(marker: String): String = assertNotNull(
            MCFPPHoverAndSignatureHandler(workspace).hover(HoverParams(document, at(marker)), analysis), marker
        ).contents.right.value
        fun labels(marker: String): Set<String> = labels(at(marker))
        fun caretLabels(): Set<String> = labels(offsetToPosition(text, caret))
        private fun labels(position: Position): Set<String> =
            MCFPPCompletionHandler(workspace).completion(CompletionParams(document, position), analysis).left.mapTo(mutableSetOf()) { it.label }
        fun errors(): List<Diagnostic> = MCFPPDiagnosticsAndTokensHandler(workspace).collectDiagnostics(analysis)
            .filter { it.severity == DiagnosticSeverity.Error }
    }
}
