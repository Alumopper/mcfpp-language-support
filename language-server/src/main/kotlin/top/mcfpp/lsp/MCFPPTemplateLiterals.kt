package top.mcfpp.lsp

import org.eclipse.lsp4j.SymbolKind
import top.mcfpp.language.McfppCodeMask
import top.mcfpp.language.TemplateLiterals
import top.mcfpp.language.StructuralTypes
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity

/** Resolves template schemas in the importing document, retaining field docs and generic arguments. */
internal class MCFPPTemplateLiterals(
    private val symbols: List<MCFPPSymbol>,
    private val resolveType: (String) -> String,
    private val accessible: (MCFPPSymbol, Int) -> Boolean
) {
    private val cache = mutableMapOf<String, List<MCFPPSymbol>?>()
    private val enumMembers by lazy {
        symbols.asSequence().filter { it.kind == SymbolKind.EnumMember }
            .groupBy { it.containerName to it.name }
    }

    fun fields(type: String): List<MCFPPSymbol>? = members(type)?.filter {
        it.kind in setOf(SymbolKind.Field, SymbolKind.Property) && !it.isSynthetic
    }

    fun members(type: String): List<MCFPPSymbol>? = members(type, emptySet())

    private fun members(type: String, seen: Set<String>): List<MCFPPSymbol>? {
        if (type in seen) return null
        if (cache.containsKey(type)) return cache[type]
        StructuralTypes.fields(type)?.let { fields ->
            return fields.map { field -> MCFPPSymbol(uri = "mcfpp:structural", name = field.name(), kind = SymbolKind.Field,
                range = Range(Position(0, 0), Position(0, 0)), typeName = field.type(), detail = field.type(), topLevel = false) }
        }
        for (operator in listOf('|', '&')) {
            val components = StructuralTypes.components(type, operator)
            if (components.isEmpty()) continue
            val branches = components.map { members(it, seen + type) ?: return null }
            val candidates = branches.flatten().filter { it.kind in setOf(SymbolKind.Field, SymbolKind.Property) }.groupBy { it.name }
            return candidates.mapNotNull { (name, fields) ->
                if (operator == '|' && branches.any { branch -> branch.none { it.name == name } }) null
                else {
                    val types = fields.mapNotNull { it.typeName }.distinct()
                    val typeName = if (operator == '&') intersectFieldTypes(types) else composedType(types, '|')
                    (fields.firstOrNull { it.typeName == typeName } ?: fields.first()).copy(typeName = typeName)
                }
            }
        }
        val base = resolveType(type.substringBefore('<').trim().removeSuffix("?"))
        val definition = symbols.firstOrNull { it.topLevel && it.name == base.substringAfterLast(':') &&
            (':' !in base || it.namespaceName == base.substringBeforeLast(':')) &&
            (it.isDataTemplate || it.kind == SymbolKind.TypeParameter) }
            ?: return null
        if (!definition.isDataTemplate) return definition.typeName?.let { members(it, seen + type) }
        val arguments = splitTypes(type.substringAfter('<', "").substringBeforeLast('>', ""))
        val substitutions = definition.parameters.filter { it.isReadOnly }.mapNotNull { it.name }.zip(arguments).toMap()
        fun substitute(value: String): String {
            if (substitutions.isEmpty()) return value
            val code = McfppCodeMask.scan(value, value.length)
            return typeIdentifier.replace(value) {
                if (code.includes(it.range.first)) substitutions[it.value] ?: it.value else it.value
            }
        }
        fun qualify(value: String): String {
            if (MCFPPLiteralTypes.scalar(value) != null) return value
            val alternatives = MCFPPLiteralTypes.union(value)
            if (alternatives.isNotEmpty()) return (MCFPPLiteralTypes.formatUnion(alternatives.map(::qualify)) ?: value) +
                if (value.endsWith('?')) "?" else ""
            MCFPPLiteralTypes.enumMember(value.removeSuffix("?"))?.let { (owner, _) ->
                if (':' !in owner && !definition.namespaceName.isNullOrEmpty() && symbols.any {
                        it.topLevel && it.kind == SymbolKind.Enum && it.name == owner && it.namespaceName == definition.namespaceName
                    }) return "${definition.namespaceName}:$value"
            }
            if ('<' in value && value.endsWith('>')) {
                val base = qualify(value.substringBefore('<'))
                return splitTypes(value.substringAfter('<').dropLast(1)).joinToString(", ", "$base<", ">") { qualify(it) }
            }
            if (':' in value.substringBefore('<')) return value
            val local = symbols.firstOrNull { it.topLevel && it.name == value.substringBefore('<').removeSuffix("?") &&
                it.namespaceName == definition.namespaceName && it.isDataTemplate } ?: return value
            return (local.namespaceName?.takeIf { it.isNotEmpty() }?.let { "$it:" } ?: "") + local.name + value.removePrefix(local.name)
        }
        val own = symbols.filter {
            it.containerName == definition.name && it.namespaceName == definition.namespaceName &&
                it.kind in setOf(SymbolKind.Field, SymbolKind.Property, SymbolKind.Method, SymbolKind.Constructor) && (!it.isStatic || it.name == "new") && !it.isEntityMember
        }.map { it.copy(typeName = (it.typeName ?: initializerType(it))?.let(::substitute)?.let(::qualify),
            parameters = it.parameters.map { parameter -> parameter.copy(typeName = qualify(substitute(parameter.typeName))) }) }
        val inherited = definition.superTypes.flatMap { members(qualify(substitute(it)), seen + type).orEmpty() }
            .filter { it.kind in setOf(SymbolKind.Field, SymbolKind.Property) || top.mcfpp.language.ContextBuiltins.isType(base) }
        return (own + inherited).distinctBy { Triple(it.name, it.kind, it.parameters.map { parameter -> parameter.typeName }) }
            .also { cache[type] = it }
    }

    private fun composedType(types: List<String>, operator: Char): String? = when (types.size) {
        0 -> null
        1 -> types.single()
        else -> types.joinToString(" $operator ", "(", ")")
    }

    private fun intersectFieldTypes(types: List<String>): String? {
        val parts = types.map { it.removeSuffix("?") }.distinct()
        val concrete = parts.filterNot { it == "any" }.ifEmpty { parts }
        val specific = concrete.filterNot { type ->
            concrete.any { other -> other != type &&
                (MCFPPLiteralTypes.scalar(other)?.primitive == type ||
                    MCFPPLiteralTypes.enumMember(other)?.first == type) }
        }
        val result = composedType(specific, '&') ?: return null
        return if (types.all { it.endsWith('?') }) "$result?" else result
    }

    private fun initializerType(field: MCFPPSymbol): String? {
        if (field.kind != SymbolKind.Field) return null
        val initializer = field.initializer ?: return null
        MCFPPLiteralTypes.valueScalar(initializer)?.let { return if (field.isReadOnly) it.canonical else it.primitive }
        val (owner, member) = MCFPPLiteralTypes.enumMember(initializer) ?: return null
        val resolved = resolveType(owner)
        val name = normalizeTypeName(resolved) ?: return null
        val namespace = resolved.substringBeforeLast(':', "").ifEmpty { owner.substringBeforeLast(':', "") }
        val candidates = enumMembers[name to member].orEmpty()
        val target = if (namespace.isNotEmpty()) candidates.singleOrNull { it.namespaceName == namespace }
            else candidates.firstOrNull { it.uri == field.uri }
                ?: candidates.firstOrNull { it.namespaceName == field.namespaceName }
                ?: candidates.singleOrNull()
        return target?.typeName?.let { if (field.isReadOnly) it else MCFPPLiteralTypes.widen(it) }
    }

    fun fieldModeDiagnostics(analysis: MCFPPDocumentAnalysis): List<Diagnostic> =
        analysis.topLevelSymbols.filter { it.isDataTemplate && it.superTypes.isNotEmpty() }.flatMap { template ->
            val inherited = template.superTypes.flatMap { fields(it).orEmpty() }.groupBy { it.name }
            analysis.typeMembers[template.name].orEmpty().filter { it.kind == SymbolKind.Field }.mapNotNull { field ->
                val base = inherited[field.name]?.firstOrNull { it.isReadOnly != field.isReadOnly } ?: return@mapNotNull null
                val mode = if (base.isReadOnly) "const" else "var"
                Diagnostic(field.selectionRange, "Inherited field '${field.name}' must remain $mode",
                    DiagnosticSeverity.Error, "mcfpp")
            }
        }

    fun schema(type: String, offset: Int): List<TemplateLiterals.Field>? = fields(type)?.map {
        TemplateLiterals.Field(it.name, it.typeName ?: "any", false, accessible(it, offset))
    }

    fun constructionError(type: String, offset: Int): String? {
        val name = resolveType(type.substringBefore('<').removeSuffix("?").trim())
        val definition = symbols.firstOrNull { it.name == name.substringAfterLast(':') && it.isDataTemplate &&
            (':' !in name || it.namespaceName == name.substringBeforeLast(':')) } ?: return null
        if (definition.isAbstract) return "Template `$type` cannot be instantiated"
        return null
    }

    companion object {
        private val typeIdentifier = Regex("[\\p{L}_$][\\p{L}\\p{N}_$]*")

        fun splitTypes(text: String): List<String> = StructuralTypes.split(text, ',').filter(String::isNotBlank)
    }
}
