package top.mcfpp.intellij.lang;

import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.ide.plugins.PluginManagerCore;
import com.intellij.openapi.extensions.PluginId;
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.testFramework.fixtures.TempDirTestFixture;
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

public final class McfppLiteralAndEnumEditorTest extends BasePlatformTestCase {
    private static final String ENUMS = """
            namespace demo
            data Packet { var amount: int = 0; var label: string = "" }
            enum Mode {
                idle = ({alpha: 1, nested: {beta: 2, gamma: 3}} as dict<nbt>),
                active = Packet(),
                other
            }
            enum Packets { primary = Packet(), backup = Packet() }
            const base = 2
            enum Numbers { computed = base + 1, written = 0 }
            """;

    @Override protected void setUp() throws Exception {
        super.setUp();
        var plugin = PluginManagerCore.getPlugin(PluginId.getId("top.mcfpp.language"));
        assertNotNull(plugin);
        VfsRootAccess.allowRootAccess(getTestRootDisposable(), plugin.getPluginPath().toString());
    }

    @Override protected TempDirTestFixture createTempDirTestFixture() {
        return new TempDirTestFixtureImpl();
    }

    public void testReadsLiteralTypeContracts() {
        var expected = List.of("\"a\\\"b\"", "-1", "0", "1b", "1s", "1L", "1.5f", "1.5d", "true", "false",
                "Mode.active", "ns:Mode.active", "(\"a\" | \"b\")?", "NBTRef<(\"a\" | \"b\")>");
        String source = "";
        for (int i = 0; i < expected.size(); i++) source += "var v" + i + ": " + expected.get(i) + ";\n";
        var file = myFixture.configureByText(McfppFileType.INSTANCE, source);
        var declarations = McfppFileModels.get(file).symbols().stream().filter(it -> it.kind() == McfppSymbolKind.FIELD)
                .map(McfppTypes::declaredType).toList();
        assertEquals(expected, declarations);
        var callable = McfppCallableInfo.fromSignature("func handle(text: (\"a, (\" | \"b\"), mode: ns:Mode.active): \"ok\"");
        assertSize(2, callable.parameters());
        assertEquals("\"ok\"", callable.returnType());
    }

    public void testEnumMemberResolutionFromTypePositionsAndPayloadInference() {
        String source = ENUMS + "func main(packets: Packets) { var m: demo:Mode.ac<caret>tive = Mode.active }";
        var file = myFixture.configureByText(McfppFileType.INSTANCE, source);
        int caret = myFixture.getCaretOffset();
        var reference = file.findReferenceAt(caret);
        assertNotNull(reference);
        var declaration = reference.resolve();
        assertNotNull(declaration);
        assertEquals(ENUMS.indexOf("active ="), declaration.getTextOffset());
        assertTrue(McfppUnresolvedReferenceInspection.isResolved(file.findElementAt(caret)));
        var members = McfppFileModels.get(file).symbols().stream()
                .filter(it -> it.kind() == McfppSymbolKind.ENUM_MEMBER && "Mode".equals(it.owner()))
                .map(McfppSymbol::name).toList();
        assertEquals(List.of("idle", "active", "other"), members);
        assertEquals("demo:Packet", McfppTemplateLiterals.expressionType(file, "Mode.active.data", caret));
        assertEquals("demo:Packet", McfppTemplateLiterals.expressionType(file, "packets.data", caret));
        assertEquals("dict<nbt>", McfppTemplateLiterals.expressionType(file, "Mode.idle.data", caret));
        assertEquals("string", McfppTemplateLiterals.expressionType(file, "Mode.other.data", caret));
        assertEquals("int", McfppTemplateLiterals.expressionType(file, "Numbers.computed.data", caret));
    }

    public void testPredicateSignatureAndStructuralGenericResult() {
        String source = """
                data A { var alpha: int }
                data B { var beta: int }
                data Packet { var value: A }
                func guard(x: (A | B)): x is A { return true }
                func unpack<T>(packet: { value: T }): T { return packet.value }
                func check(value: (A | B), packet: Packet) {
                    <caret>var result = unpack(packet)
                }
                """;
        var file = myFixture.configureByText(McfppFileType.INSTANCE, source);
        var model = McfppFileModels.get(file);
        var guard = model.symbols().stream().filter(symbol -> symbol.name().equals("guard")).findFirst().orElseThrow();
        assertTrue(guard.signature(), guard.signature().endsWith("x is A"));
        assertEquals("bool", McfppCallableInfo.from(guard).returnType());
        int offset = myFixture.getCaretOffset();
        assertEquals("bool", McfppTemplateLiterals.expressionType(file, "guard(value)", offset));
        assertEquals("A", McfppTemplateLiterals.expressionType(file, "unpack(packet)", offset));
        var keyword = file.findElementAt(file.getText().indexOf(" is A") + 1);
        assertNotNull(keyword);
        assertEquals(McfppTokenTypes.KEYWORD, keyword.getNode().getElementType());
    }

    public void testTemplateFieldsValidateLiteralIdentity() {
        var file = (McfppFile) myFixture.configureByText(McfppFileType.INSTANCE, """
                data Config {
                    var mode: ("fast" | "safe")
                    var level: -1
                }
                func main() {
                    const fast = "fast"
                    var ordinary = "fast"
                    var byLiteral: Config = { mode: "safe", level: -1 }
                    var byConstant: Config = { mode: fast, level: -1 }
                    var outside: Config = { mode: "slow", level: 1 }
                    var widened: Config = { mode: ordinary, level: -1 }
                }
                """);
        var problems = McfppTemplateLiterals.literalDiagnostics(file);
        assertEquals(List.of("\"slow\"", "1", "ordinary"), problems.stream()
                .map(it -> file.getText().substring(it.start(), it.end()).strip()).toList());
        var highlights = myFixture.doHighlighting().stream().filter(it -> it.getDescription() != null &&
                it.getDescription().contains("type mismatch")).toList();
        assertSize(3, highlights);
    }

    public void testContextualDecimalFieldsAndWidening() {
        var file = (McfppFile) myFixture.configureByText(McfppFileType.INSTANCE, """
                data Decimals {
                    var bare: 1.5
                    var doubleLiteral: 1.5d
                    var alternatives: (-1.5 | 2.5)
                    var floatLiteral: 1.5f
                }
                func main() {
                    var widened = 1.5
                    const saved = 1.5
                    var direct: Decimals = { bare: 1.5, doubleLiteral: 1.5, alternatives: (-(1.5)), floatLiteral: 1.5 }
                    var suffixes: Decimals = { bare: 1.5d, doubleLiteral: 1.5d, alternatives: 2.5d, floatLiteral: 1.5f }
                    var mismatch: Decimals = { bare: 1.5f, doubleLiteral: saved, alternatives: -1.5f, floatLiteral: 1.5d }
                }
                """);
        var problems = McfppTemplateLiterals.literalDiagnostics(file);
        assertEquals(List.of("1.5f", "saved", "-1.5f", "1.5d"), problems.stream()
                .map(it -> file.getText().substring(it.start(), it.end()).strip()).toList());
        int offset = file.getText().indexOf("var direct");
        assertEquals("float", McfppTemplateLiterals.expressionType(file, "widened", offset));
    }

    public void testCompletionShowsValuesAndEnumMembers() {
        assertContainsElements(complete("func main() { var x: (\"a\" | \"b\") = <caret> }"), "\"a\"", "\"b\"");
        assertContainsElements(complete("func main(x: (\"a\" | \"b\")) { if (x == <caret>) {} }"), "\"a\"", "\"b\"");
        assertContainsElements(complete("""
                func handle(x: (1 | 2)) {}
                func main() { handle(<caret>) }
                """), "1", "2");
        assertContainsElements(complete(ENUMS + "func main() { var m: demo:Mode.<caret> }"), "idle", "active", "other");
        assertContainsElements(complete(ENUMS + """
                func main() { var m: (Mode.active | Mode.other) = <caret> }
                """), "Mode.active", "Mode.other");
        assertContainsElements(complete(ENUMS + "func main(p: Packets) { var x = p.data.<caret> }"), "amount", "label");
    }

    public void testTemplateParentCompletionAfterColon() {
        var labels = complete("""
                data First {}
                abstract data Second {}
                final data Sealed {}
                enum Mode { enabled }
                data Derived<T>: <caret> {}
                """);
        assertContainsElements(labels, "First", "Second");
        assertDoesntContain(labels, "Sealed", "Mode", "Derived", "int");
    }

    private Set<String> complete(String source) {
        myFixture.configureByText(McfppFileType.INSTANCE, source);
        var items = myFixture.completeBasic();
        assertNotNull(items);
        return Arrays.stream(items).map(LookupElement::getLookupString).collect(Collectors.toSet());
    }
}
