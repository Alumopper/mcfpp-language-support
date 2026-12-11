package top.mcfpp.lsp

import org.junit.jupiter.api.Test
import top.mcfpp.library.format.LibraryModelCodec
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.*
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class MCFPPNullableLibraryTest {
    @Test fun `compiled library preserves parameter presence separately from defaults`() {
        val namespace = "fixture"
        val environment = EnvironmentId(1)
        val function = DeclarationId(1)
        val nullable = DeclarationId(2)
        val required = DeclarationId(3)
        val int = TypeRef(1)
        fun common(name: String, tag: Int, owner: DeclarationId? = null, flags: Long = 0) = DeclCommon(
            DeclarationKey(namespace, if (owner == null) emptyList() else listOf(DeclarationPathPart(2, "read")), tag, name),
            null, name, owner, environment, DeclarationAccess.PUBLIC, flags
        )
        val records = listOf(
            FunctionDeclaration(common("read", 2, flags = DeclarationFlags.ABSTRACT), FunctionExecutionKind.ORDINARY,
                null, emptyList(), listOf(nullable, required), int, null, null),
            ValueDeclaration(common("nullable", 5, function, DeclarationFlags.NULLABLE),
                ValueRole.NORMAL_PARAMETER, ValueStorage.PARAMETER, int, null, null, null, parameterIndex = 0),
            ValueDeclaration(common("required", 5, function),
                ValueRole.NORMAL_PARAMETER, ValueStorage.PARAMETER, int, null, null, null, parameterIndex = 1)
        )
        val model = LibraryModel(
            LibraryManifest(PackageKey("fixture:params", "1"), "main", LibraryTarget("26.3"),
                entryEnvironments = listOf(environment), rootDeclarations = listOf(function)),
            LibraryDeclarations(records, listOf(EnvironmentRecord(namespace, emptyList()))),
            LibraryTables(listOf(LibraryType.Builtin("int")), emptyList()),
            LibrarySyntax(emptyList(), emptyList(), emptyList())
        )
        val encoded = LibraryModelCodec(emptyList()).encode(model)
        val symbol = librarySymbols(encoded, "file:///params.mclib", standard = false).single()
        assertEquals(listOf("int?", "int"), symbol.parameters.map { it.typeName })
        assertFalse(symbol.parameters.first().hasDefault)
    }
}
