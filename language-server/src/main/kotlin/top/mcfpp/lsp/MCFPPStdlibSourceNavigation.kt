package top.mcfpp.lsp

import org.eclipse.lsp4j.Location
import top.mcfpp.language.CompilerEditorResources
import java.util.concurrent.ConcurrentHashMap

internal object MCFPPStdlibSourceNavigation {
    private val pathsByNamespace by lazy {
        CompilerEditorResources.open("editor/stdlib-source-index.txt")?.bufferedReader()?.useLines { lines ->
            lines.map { it.split('\t', limit = 2) }.filter { it.size == 2 }.groupBy({ it[0] }, { it[1] })
        }.orEmpty()
    }
    private val declarations = ConcurrentHashMap<Pair<String, String>, List<MCFPPSymbol>>()

    fun definition(symbol: MCFPPSymbol, targetVersion: String): Location? {
        val namespace = symbol.namespaceName ?: return null
        val candidates = declarations.computeIfAbsent(namespace to targetVersion) {
            pathsByNamespace[namespace].orEmpty().flatMap { path ->
                val text = CompilerEditorResources.open("editor/stdlib-sources/$path")
                    ?.bufferedReader()?.use { it.readText() } ?: return@flatMap emptyList()
                MCFPPDocumentIndex.analyze("mcfpp-stdlib-declaration:/$path", text, targetVersion).symbols
                    .filter { it.topLevel || it.containerName != null }
            }
        }.filter {
            it.name == symbol.name && it.kind == symbol.kind &&
                normalizeTypeName(it.containerName) == normalizeTypeName(symbol.containerName) &&
                it.parameters.map { parameter -> parameter.isReadOnly } == symbol.parameters.map { parameter -> parameter.isReadOnly }
        }
        val declaration = candidates.singleOrNull() ?: candidates.singleOrNull { candidate ->
            candidate.parameters.map { normalizeTypeName(it.typeName) } == symbol.parameters.map { normalizeTypeName(it.typeName) }
        }
        return declaration?.location()?.let(MCFPPValueMembers::resolveDeclaration)
    }
}
