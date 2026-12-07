package top.mcfpp.lsp

import org.eclipse.lsp4j.SymbolKind
import top.mcfpp.library.format.CompoundCodec
import top.mcfpp.library.format.LibraryModelCodec
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.*
import kotlin.test.assertEquals

internal fun assertLiteralLibraryRoundtrip() {
    val namespace = "library"
    val environment = EnvironmentId(1)
    fun common(name: String, kind: Int, owner: DeclarationId? = null) = DeclCommon(
        DeclarationKey(namespace, if (owner == null) emptyList() else listOf(DeclarationPathPart(8, "Mode")), kind, name),
        null, name, owner, environment, DeclarationAccess.PUBLIC, 0
    )
    val mode = DeclarationId(1)
    val idle = DeclarationId(2)
    val active = DeclarationId(3)
    val empty = DeclarationId(4)
    val types = mutableListOf<LibraryType>()
    val constants = mutableListOf<ConstantValue>()
    fun type(value: LibraryType) = TypeRef(types.size + 1L).also { types.add(value) }
    fun constant(value: ConstantValue) = ConstantRef(constants.size + 1L).also { constants.add(value) }
    val int = type(LibraryType.Builtin("int"))
    val string = type(LibraryType.Builtin("string"))
    val modeType = type(LibraryType.Declaration(DeclarationReference.Local(mode)))
    val declarations = mutableListOf<LibraryDeclaration>(
        EnumDeclaration(common("Mode", 8), listOf(idle, active)),
        EnumMemberDeclaration(common("idle", 9, mode), 0, constant(ConstantValue.Nbt("\"idle\"")), string,
            constant(ConstantValue.Text("idle"))),
        EnumMemberDeclaration(common("active", 9, mode), 1, constant(ConstantValue.Nbt("1")), int,
            constant(ConstantValue.Integral(1))),
        EnumDeclaration(common("Empty", 8), emptyList())
    )
    val literalTypes = listOf(
        "\"a\\\"b\"" to (string to ConstantValue.Text("a\"b")),
        "1" to (int to ConstantValue.Integral(1)),
        "-1" to (int to ConstantValue.Integral(-1)),
        "1b" to (type(LibraryType.Builtin("byte")) to ConstantValue.Integral(1)),
        "1s" to (type(LibraryType.Builtin("short")) to ConstantValue.Integral(1)),
        "1L" to (type(LibraryType.Builtin("long")) to ConstantValue.Integral(1)),
        "1.5f" to (type(LibraryType.Builtin("float")) to ConstantValue.FloatBits(1.5f.toRawBits())),
        "1.5d" to (type(LibraryType.Builtin("double")) to ConstantValue.DoubleBits(1.5.toRawBits())),
        "true" to (type(LibraryType.Builtin("bool")) to ConstantValue.Bool(true)),
        "false" to (type(LibraryType.Builtin("bool")) to ConstantValue.Bool(false)),
        "library:Mode.active" to (modeType to ConstantValue.Text("active"))
    )
    val fixtureSymbols = literalTypes.mapIndexed { index, (_, literal) ->
        val name = "literal$index"
        val declaration = DeclarationId(declarations.size + 1L)
        val (primitive, value) = literal
        declarations += ValueDeclaration(common(name, 5), ValueRole.GLOBAL, ValueStorage.VAR,
            type(LibraryType.Literal(primitive, constant(value))), null, null, null)
        declaration
    }
    val model = LibraryModel(
        LibraryManifest(PackageKey("test:editor-literals", "1"), "main", LibraryTarget("26.3"),
            entryEnvironments = listOf(environment), rootDeclarations = listOf(mode, empty) + fixtureSymbols),
        LibraryDeclarations(declarations, listOf(EnvironmentRecord(namespace, emptyList()))),
        LibraryTables(types, constants),
        LibrarySyntax(emptyList(), emptyList(), emptyList())
    )
    val encoded = LibraryModelCodec(listOf(CompoundCodec)).encode(model)
    val symbols = librarySymbols(encoded, "file:///editor-literals.mclib", false).associateBy { it.name }
    assertEquals(literalTypes.map { it.first }, literalTypes.indices.map { symbols.getValue("literal$it").typeName })
    assertEquals("library:Mode.active", symbols.getValue("active").typeName)
    assertEquals(SymbolKind.EnumMember, symbols.getValue("active").kind)
    assertEquals("int", symbols.getValue("active").enumDataType)
    assertEquals("string", symbols.getValue("idle").enumDataType)
    assertEquals("(string | int)", symbols.getValue("Mode").enumDataType)
    assertEquals("nbt", symbols.getValue("Empty").enumDataType)
}
