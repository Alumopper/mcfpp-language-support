package top.mcfpp.lsp

import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.SymbolKind
import top.mcfpp.language.EnumProperties
import top.mcfpp.syntax.IdentifierSyntax

internal fun MCFPPWorkspaceView.resolveReceiverType(analysis: MCFPPDocumentAnalysis, receiver: String): String? {
    enumDeclaration(analysis, receiver)?.let { return receiver }
    resolveGlobalSymbol(analysis, receiver, Position(0, 0))
        ?.takeIf { it.kind in TYPE_SYMBOL_KINDS }
        ?.let { return it.name }
    return resolveImportedTypeName(analysis, receiver)
}

internal fun MCFPPWorkspaceView.enumDeclaration(analysis: MCFPPDocumentAnalysis, type: String): MCFPPSymbol? {
    val name = type.trim().removeSuffix("?").trimEnd()
    val simple = sourceIdentifier(name.substringAfterLast(':')) ?: return null
    val namespace = if (':' in name) resolveNamespaceQualifier(analysis, name.substringBeforeLast(':')) else null
    val imported = analysis.imports.firstOrNull { namespace == null && it.importedName != "*" && (it.alias ?: it.importedName) == simple }
    val targetNamespace = namespace ?: imported?.namespace
    val currentNamespace = analysis.namespaceName ?: namespaceForUri(analysis.uri)
    return enumDeclarations(imported?.importedName ?: simple).asSequence()
        .filter { symbol ->
            val ownerNamespace = symbol.namespaceName ?: namespaceForUri(symbol.uri)
            if (targetNamespace != null) ownerNamespace == targetNamespace
            else symbol.uri == analysis.uri || symbol.isStdlib ||
                ownerNamespace != null && (ownerNamespace == currentNamespace || analysis.imports.any {
                    it.namespace == ownerNamespace && (it.importedName == "*" || it.importedName == symbol.name)
                })
        }
        .maxWithOrNull(compareBy({ it.uri == analysis.uri }, { it.namespaceName == currentNamespace }, { !it.isStdlib }))
}

internal fun MCFPPWorkspaceView.enumMemberDeclaration(analysis: MCFPPDocumentAnalysis, type: String): MCFPPSymbol? {
    val (typeName, member) = MCFPPLiteralTypes.enumMember(type) ?: return null
    val owner = enumDeclaration(analysis, typeName) ?: return null
    return enumMembers(owner).firstOrNull { it.name == IdentifierSyntax.canonicalName(member) }
}

internal fun MCFPPWorkspaceView.contextualEnumMembers(analysis: MCFPPDocumentAnalysis, position: Position): List<MCFPPSymbol> {
    val offset = MCFPPTextChanges.positionToOffset(analysis.text, position)
    var start = offset
    while (start > 0 && Character.isUnicodeIdentifierPart(analysis.text[start - 1])) start--
    val expected = templateContext(analysis).first.expectedValueTypes(start).distinct().singleOrNull() ?: return emptyList()
    return enumDeclaration(analysis, expected)?.let(::enumMembers).orEmpty()
}

internal fun MCFPPSymbol.isFactoryMember() = name == "new" && kind == SymbolKind.Method && isStatic && containerName != null

internal fun MCFPPWorkspaceView.factoryTypeReceiver(analysis: MCFPPDocumentAnalysis, receiver: String, position: Position): Boolean {
    val head = receiver.substringBefore('<').trim()
    if (':' !in head) resolveLocalSymbol(analysis, head, position)?.let { return it.kind in TYPE_DEFINITION_SYMBOL_KINDS }
    val namespace = head.substringBeforeLast(':', "").ifEmpty { null }
    return resolveGlobalSymbol(analysis, head.substringAfterLast(':'), position, namespace)?.kind in TYPE_DEFINITION_SYMBOL_KINDS
}

internal fun MCFPPWorkspaceView.receiverMembers(analysis: MCFPPDocumentAnalysis, receiver: String, type: String, position: Position): List<MCFPPSymbol> {
    val owner = enumDeclaration(analysis, type)
    if (owner != null && enumDeclaration(analysis, receiver) == owner &&
        resolveLocalSymbol(analysis, receiver, position)?.kind in setOf(null, SymbolKind.Enum))
        return enumMembers(owner)
    return accessibleMemberSymbolsForType(analysis, type, position).let { members ->
        if (!top.mcfpp.language.ContextBuiltins.isType(type)) return@let members
        val executor = contextExecutorType(analysis, receiver, position) ?: return@let members
        members.map { if (it.name == "executor") it.copy(typeName = executor, detail = executor) else it }
    }
}

private fun MCFPPWorkspaceView.enumProperties(analysis: MCFPPDocumentAnalysis, type: String): List<MCFPPSymbol>? {
    var owner = enumDeclaration(analysis, type)
    val dataType = if (owner != null) owner.enumDataType else {
        val baseType = type.trim().removeSuffix("?").trimEnd()
        val alternatives = MCFPPLiteralTypes.union(baseType).ifEmpty { listOf(baseType) }
        val members = alternatives.map { enumMemberDeclaration(analysis, it) ?: return null }
        val first = members.firstOrNull() ?: return null
        if (members.any { it.containerName != first.containerName || it.uri != first.uri || it.namespaceName != first.namespaceName }) return null
        owner = first
        enumDataUnion(members.map { it.enumDataType })
    }
    val declaration = owner ?: return null
    return EnumProperties.types(dataType).map { (name, result) ->
        declaration.copy(name = name, kind = SymbolKind.Property, typeName = result, detail = result, receiverType = type,
            containerName = declaration.containerName ?: declaration.name, topLevel = false, isStatic = false,
            isReadOnly = true, isSynthetic = true, enumDataType = null,
            documentation = "Read-only enum property.")
    }
}

internal fun MCFPPWorkspaceView.memberSymbolsForType(
    analysis: MCFPPDocumentAnalysis,
    receiverType: String
): List<MCFPPSymbol> {
    enumProperties(analysis, receiverType)?.let { return it }
    MCFPPVectors.members(receiverType)?.let {
        return if (top.mcfpp.language.VectorTypes.nativeOperations(analysis.targetVersion)) it else emptyList()
    }
    MCFPPLiteralTypes.memberOwner(receiverType)?.takeIf { it != receiverType }?.let {
        return memberSymbolsForType(analysis, it)
    }
    MCFPPEntityTemplates.templateOf(receiverType)?.let { template ->
        return entityReferenceMembers(analysis, template)
    }
    val normalizedReceiverType = normalizeTypeName(receiverType) ?: return emptyList()
    val cacheKey = receiverType
    val memberSymbolsCache = symbolCaches.forDocument(analysis).members
    memberSymbolsCache[cacheKey]?.let { return it }
    val qualifiedBuiltin = MCFPPValueMembers.hasQualifiedOwner(normalizedReceiverType)
    val intrinsicReceiver = if (qualifiedBuiltin && ':' !in receiverType.substringBefore('<')) {
        visibleGlobalSymbolsForDocument(analysis).firstOrNull { it.name == normalizedReceiverType && it.kind == SymbolKind.Class }
            ?.namespaceName?.let { "$it:$receiverType" } ?: receiverType
    } else receiverType
    val intrinsic = MCFPPValueMembers.members(intrinsicReceiver)
    receiverType.nbtAddressSchema()?.let { schema ->
        val fields = templateSchema(analysis).fields(schema).orEmpty().filter { it.isAddressable && !it.isReadOnly }.mapNotNull { field ->
            field.typeName?.let { field.copy(typeName = "NBTRef<$it>", detail = "NBTRef<$it>") }
        }
        return (fields + intrinsic).also { memberSymbolsCache[cacheKey] = it }
    }
    templateSchema(analysis).members(receiverType)?.let { declared ->
        val members = mergeMemberMetadata(declared, intrinsic + MCFPPValueMembers.compoundNbtMembers(receiverType))
        memberSymbolsCache[cacheKey] = members
        return members
    }
    val visibleSymbols = visibleGlobalSymbolsForDocument(analysis)
    val receiverMacros = visibleSymbols.asSequence()
        .filter { it.isMacro && it.receiverType != null }
        .mapNotNull { symbol ->
            val bindings = MCFPPMacroExtraction.receiverBindings(
                symbol.receiverType.orEmpty(), receiverType, symbol.typeParameters.toSet()
            ) ?: return@mapNotNull null
            MCFPPValueMembers.substitute(symbol.copy(receiverType = receiverType, containerName = receiverType), bindings)
        }
        .toList()
    val membersByOwner = visibleSymbols
        .asSequence()
        .filter { (it.containerName != null || it.receiverType != null) && !(it.isMacro && it.receiverType != null) }
        .groupBy { normalizeTypeName(it.containerName ?: it.receiverType).orEmpty() }
    val typesByName = visibleSymbols
        .asSequence()
        .filter { it.topLevel && it.kind in TYPE_SYMBOL_KINDS }
        .groupBy { normalizeTypeName(it.name).orEmpty() }
    val pending = ArrayDeque<String>()
    val visitedTypes = mutableSetOf<String>()
    val members = linkedMapOf<String, MCFPPSymbol>()
    pending.addLast(normalizedReceiverType)
    while (pending.isNotEmpty()) {
        val currentType = pending.removeFirst()
        if (!visitedTypes.add(currentType)) {
            continue
        }
        membersByOwner[currentType].orEmpty()
            .filterNot { it.isEntityMember }
            .forEach { symbol ->
                val key = listOf(symbol.name, symbol.kind.name, parameterSignatureKey(symbol)).joinToString("|")
                members.putIfAbsent(key, if (symbol.name == "dat" && currentType == "entity")
                    symbol.withDataView(entityDataView(analysis, normalizedReceiverType)) else symbol)
            }
        // Intrinsic summon declarations are reconstructed by the compiler when a
        // library is imported, so they do not appear in its exported members.
        if (membersByOwner[currentType].orEmpty().none { it.name == "summon" }) {
            typesByName[currentType].orEmpty().firstOrNull { it.isEntityTemplate }?.let { template ->
                for (parameters in listOf(emptyList(), listOf(MCFPPFunctionParameter("d", "nbt")))) {
                    val summon = template.copy(name = "summon", kind = SymbolKind.Method,
                        containerName = currentType, receiverType = currentType, topLevel = false,
                        detail = "EntityRef<$currentType>", typeName = "EntityRef<$currentType>",
                        parameters = parameters, isEntityTemplate = false, isEntityMember = false, isSynthetic = true)
                    val key = listOf(summon.name, summon.kind.name, parameterSignatureKey(summon)).joinToString("|")
                    members.putIfAbsent(key, summon)
                }
            }
        }
        typesByName[currentType].orEmpty().forEach { typeSymbol ->
            typeSymbol.superTypes.forEach { superType ->
                normalizeTypeName(superType)
                    ?.takeIf { it !in visitedTypes }
                    ?.let(pending::addLast)
            }
        }
        top.mcfpp.language.EntityBuiltins.parent(currentType)?.let(pending::addLast)
    }
    val resolved = mergeMemberMetadata(members.values + receiverMacros, intrinsic).flatMap { symbol ->
        if (!symbol.isMacro || symbol.receiverType == null) return@flatMap listOf(symbol)
        val imports = analysis.imports.filter {
            it.namespace == symbol.namespaceName && it.importedName == symbol.name && it.alias != null
        }
        val originalVisible = symbol.isStdlib || symbol.uri == analysis.uri || symbol.namespaceName == analysis.namespaceName ||
            analysis.imports.any { it.namespace == symbol.namespaceName &&
                (it.importedName == "*" || it.importedName == symbol.name && it.alias == null) }
        if (imports.isEmpty()) listOf(symbol) else listOfNotNull(symbol.takeIf { originalVisible }) +
            imports.map { symbol.copy(name = it.alias!!) }
    }
    return resolved.also { memberSymbolsCache[cacheKey] = it }
}

private fun mergeMemberMetadata(declared: Collection<MCFPPSymbol>, intrinsic: List<MCFPPSymbol>): List<MCFPPSymbol> =
    (declared.filterNot { candidate -> intrinsic.any {
        (candidate.isSynthetic || candidate.isStdlib && candidate.isExternal && candidate.isMacro && it.isMacro) &&
            it.name == candidate.name && parameterSignatureKey(it).filterNot(Char::isWhitespace) ==
            parameterSignatureKey(candidate).filterNot(Char::isWhitespace)
    } } + intrinsic).distinctBy { it.name to parameterSignatureKey(it).filterNot(Char::isWhitespace) }

/**
 * Members of `EntityRef<T>`: the entity members declared on the template ancestry
 * plus the compiler-owned members of the built-in entity kind that ancestry reaches.
 */

private fun MCFPPWorkspaceView.entityReferenceMembers(analysis: MCFPPDocumentAnalysis, template: String): List<MCFPPSymbol> {
    val cacheKey = "EntityRef<$template>"
    val memberSymbolsCache = symbolCaches.forDocument(analysis).members
    memberSymbolsCache[cacheKey]?.let { return it }
    val symbols = visibleGlobalSymbolsForDocument(analysis)
    val owners = MCFPPEntityTemplates.owners(symbols, template)
    val members = linkedMapOf<String, MCFPPSymbol>()
    owners.forEach { owner ->
        symbols.asSequence()
            .filter { it.isEntityMember && normalizeTypeName(it.containerName) == owner }
            .forEach { symbol ->
                val key = listOf(symbol.name, symbol.kind.name, parameterSignatureKey(symbol)).joinToString("|")
                members.putIfAbsent(key, symbol)
            }
        if (owner == "entity" || top.mcfpp.language.EntityBuiltins.TYPES.contains(owner)) symbols.asSequence()
            .filter { it.containerName != null && normalizeTypeName(it.containerName) == owner && !it.isEntityMember }
            .forEach { symbol ->
                val key = listOf(symbol.name, symbol.kind.name, parameterSignatureKey(symbol)).joinToString("|")
                members.putIfAbsent(key, symbol)
            }
    }
    val kind = MCFPPEntityTemplates.kindOf(symbols, template)
    val intrinsic = MCFPPValueMembers.members("entity", includeUniversal = false)
    return mergeMemberMetadata(members.values, intrinsic).map {
        if (it.name == "dat" && it.containerName == "entity") it.withDataView(entityDataView(analysis, kind)) else it
    }.also { memberSymbolsCache[cacheKey] = it }
}

private fun MCFPPSymbol.withDataView(type: String): MCFPPSymbol = copy(detail = type, typeName = type)

internal fun MCFPPWorkspaceView.accessibleMemberSymbolsForType(
    analysis: MCFPPDocumentAnalysis,
    receiverType: String,
    position: Position
): List<MCFPPSymbol> {
    val currentType = analysis.innermostTypeScope(position)?.name
    return memberSymbolsForType(analysis, receiverType).filter { symbol ->
        isMemberAccessible(analysis, symbol, position, currentType)
    }
}

internal fun MCFPPWorkspaceView.isMemberAccessible(
    analysis: MCFPPDocumentAnalysis,
    symbol: MCFPPSymbol,
    position: Position,
    currentType: String? = analysis.innermostTypeScope(position)?.name
): Boolean {
    val owner = symbol.containerName ?: symbol.receiverType ?: return true
    return when (symbol.accessModifier) {
        MCFPPAccessModifier.PUBLIC -> true
        MCFPPAccessModifier.PRIVATE -> currentType != null && normalizeTypeName(currentType) == normalizeTypeName(owner)
        MCFPPAccessModifier.PROTECTED -> currentType != null && isTypeOrSubtype(analysis, currentType, owner)
    }
}

internal fun MCFPPWorkspaceView.isTypeOrSubtype(
    analysis: MCFPPDocumentAnalysis,
    actualType: String,
    expectedType: String
): Boolean {
    val expected = normalizeTypeName(expectedType) ?: return false
    val actual = normalizeTypeName(actualType) ?: return false
    if (actual == expected) {
        return true
    }
    return inheritanceDistance(analysis, actual.lowercase(), expected.lowercase()) != null
}

internal fun MCFPPWorkspaceView.inheritanceDistance(
    analysis: MCFPPDocumentAnalysis,
    actualType: String,
    expectedType: String
): Int? {
    if (actualType == expectedType) {
        return 0
    }
    val typesByName = visibleGlobalSymbolsForDocument(analysis)
        .asSequence()
        .filter { it.topLevel && it.kind in TYPE_SYMBOL_KINDS }
        .groupBy { it.name.lowercase() }
    val pending = ArrayDeque<Pair<String, Int>>()
    val visited = mutableSetOf<String>()
    pending.addLast(actualType to 0)
    while (pending.isNotEmpty()) {
        val (current, distance) = pending.removeFirst()
        if (!visited.add(current)) {
            continue
        }
        for (symbol in typesByName[current].orEmpty()) {
            for (superType in symbol.superTypes) {
                val normalizedSuperType = normalizeTypeName(superType)?.lowercase() ?: continue
                if (normalizedSuperType == expectedType) {
                    return distance + 1
                }
                if (normalizedSuperType !in visited) {
                    pending.addLast(normalizedSuperType to distance + 1)
                }
            }
        }
    }
    return null
}

internal fun MCFPPWorkspaceView.expandTypeAlias(
    analysis: MCFPPDocumentAnalysis,
    typeName: String,
    visited: Set<String> = emptySet()
): String {
    val normalized = normalizeTypeName(typeName) ?: return typeName
    if (normalized in visited) {
        return typeName
    }
    val aliasTarget = visibleGlobalSymbolsForDocument(analysis)
        .asSequence()
        .filter { it.topLevel && it.kind == SymbolKind.TypeParameter }
        .firstOrNull { normalizeTypeName(it.name) == normalized }
        ?.typeName
        ?.takeIf { normalizeTypeName(it) != normalized }
        ?: return typeName
    return expandTypeAlias(analysis, aliasTarget, visited + normalized)
}
