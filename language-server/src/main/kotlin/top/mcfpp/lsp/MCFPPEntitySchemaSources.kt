package top.mcfpp.lsp

import org.eclipse.lsp4j.SymbolKind
import top.mcfpp.language.CompilerEditorResources
import java.util.concurrent.ConcurrentHashMap

internal object MCFPPEntitySchemaSources {
    private val locations = ConcurrentHashMap<String, Map<Pair<String?, String>, MCFPPSymbol>>()
    fun invalidate() = locations.clear()

    fun withLocations(schemas: List<MCFPPSymbol>, target: String): List<MCFPPSymbol> {
        val declarations = locations.computeIfAbsent(target, ::readLocations)
        return schemas.map { symbol ->
            if (!symbol.isEntitySchemaSymbol()) return@map symbol
            val declaration = declarations[symbol.containerName to symbol.name] ?: return@map symbol
            symbol.copy(uri = declaration.uri, range = declaration.range,
                fullRange = declaration.fullRange, documentation = declaration.documentation ?: symbol.documentation)
        }
    }

    private fun readLocations(target: String): Map<Pair<String?, String>, MCFPPSymbol> = buildMap {
        val files = CompilerEditorResources.open("editor/entity-schema-sources.txt")?.bufferedReader()
            ?.use { it.readLines().filter(String::isNotBlank) }.orEmpty()
        for (file in files) {
            val resource = "entity-schema/$file"
            val text = CompilerEditorResources.open("editor/stdlib-sources/$resource")?.bufferedReader()
                ?.use { it.readText() } ?: continue
            val uri = "mcfpp-stdlib-declaration:/$resource"
            val analysis = MCFPPDocumentIndex.analyze(uri, text, target)
            analysis.symbols.filter { it.isDataTemplate || it.kind == SymbolKind.Field }.forEach {
                put(it.containerName to it.name, it)
            }
        }
    }
}
