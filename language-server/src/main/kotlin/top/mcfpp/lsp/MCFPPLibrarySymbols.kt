package top.mcfpp.lsp

import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SymbolKind
import top.mcfpp.library.format.CompoundCodec
import top.mcfpp.library.format.LibraryModelCodec
import top.mcfpp.library.format.NativeCodec
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.*

/** Read editor metadata without binding compiler globals or loading library providers. */
internal fun librarySymbols(bytes: ByteArray, uri: String, standard: Boolean, sources: MCFPPSourceJarResolver? = null): List<MCFPPSymbol> {
    val model = LibraryModelCodec(listOf(CompoundCodec, NativeCodec)).decode(bytes)
    val declarations = model.declarations
    fun qualifiedDeclarationName(reference: DeclarationReference): String = when (reference) {
        is DeclarationReference.Local -> declarations.declaration(reference.target).common.let { common ->
            val namespace = declarations.environment(common.environment).namespace
            if (namespace.isEmpty()) common.name else "$namespace:${common.name}"
        }
        is DeclarationReference.Dependency -> reference.key.let { key ->
            if (key.namespace.isEmpty()) key.name else "${key.namespace}:${key.name}"
        }
    }
    fun typeName(reference: TypeRef?, depth: Int = 0): String {
        if (reference == null) return "void"
        if (depth > 24) return "any"
        fun nested(value: TypeRef) = typeName(value, depth + 1)
        return when (val type = model.tables.type(reference)) {
            is LibraryType.Builtin -> when (type.key) {
                "context.base" -> "Context"
                "context.dimension" -> "DimensionContext"
                "context.pos" -> "PosContext"
                "context.rotation" -> "RotationContext"
                "context.anchor" -> "AnchorContext"
                "context.entity" -> "EntityContext"
                "context.execution" -> "ExecutionContext"
                "context.entity_execution" -> "EntityExecutionContext"
                "context.relation" -> "RelationContext"
                "context.position" -> "ContextPosition"
                "context.bound.rotation" -> "ContextRotation"
                "context.bound.dimension" -> "ContextDimension"
                "context.bound.anchor" -> "ContextAnchor"
                "constructor:NBTView" -> "NBTView"
                else -> type.key.removePrefix("entity.").removePrefix("constructor:")
            }
            is LibraryType.Declaration -> qualifiedDeclarationName(type.target)
            is LibraryType.Parameter -> {
                val owner = (type.owner as? DeclarationReference.Local)?.let { declarations.declaration(it.target) }
                val parameters = when (owner) {
                    is FunctionDeclaration -> owner.readonly
                    is CompoundDeclaration -> owner.readonly
                    else -> emptyList()
                }
                if (owner is MacroDeclaration) owner.binding.genericParameters.getOrNull(type.index.toInt())?.name ?: "T${type.index}"
                else parameters.getOrNull(type.index.toInt())?.let { declarations.declaration(it).common.name } ?: "T${type.index}"
            }
            is LibraryType.Applied -> "${nested(type.constructor)}<${type.arguments.joinToString(", ", transform = ::nested)}>"
            is LibraryType.Specialized -> nested(type.constructor)
            is LibraryType.Union -> type.alternatives.joinToString(" | ", "(", ")", transform = ::nested)
            is LibraryType.Intersection -> type.components.joinToString(" & ", "(", ")", transform = ::nested)
            is LibraryType.Object -> type.fields.joinToString(", ", "{ ", " }") { "${it.name}: ${nested(it.type)}${if (it.optional) "?" else ""}" }
            is LibraryType.Literal -> renderLibraryLiteral(nested(type.primitive), model.tables.constant(type.value))
            is LibraryType.Function -> (if (type.contexts.isEmpty()) "" else "context(${type.contexts.joinToString(", ", transform = ::nested)}) ") +
                "(${type.parameters.joinToString(", ", transform = ::nested)}) -> ${nested(type.result)}"
            is LibraryType.NbtRef -> "NBTRef<${nested(type.value)}>"
            is LibraryType.UnresolvedNominal -> type.name
            is LibraryType.Dependent -> dependentTypeName(model, model.syntax.node(type.syntax), ::qualifiedDeclarationName) ?: "any"
        }
    }
    fun valueType(value: ValueDeclaration) =
        typeName(value.type) + if (value.common.flags and DeclarationFlags.NULLABLE != 0L) "?" else ""
    fun parameters(readonly: List<DeclarationId>, normal: List<DeclarationId>) = (readonly + normal).mapNotNull { id ->
        (declarations.declaration(id) as? ValueDeclaration)?.let {
            MCFPPFunctionParameter(it.common.name, valueType(it), it.defaultBody != null || it.frozen != null,
                isReadOnly = id in readonly, resourceKind = it.resourceKind)
        }
    }
    fun macroType(type: MacroType): String = when (type) {
        is MacroType.Source -> typeName(type.type)
        is MacroType.Callback -> "(${type.parameters.joinToString(", ") { macroType(it.type) }}) -> ${macroType(type.result)}"
    }
    fun macroParameter(parameter: MacroParameter): MCFPPFunctionParameter =
        MCFPPFunctionParameter(parameter.name, macroType(parameter.type), macroMode = parameter.mode,
            macroCallbackParameters = (parameter.type as? MacroType.Callback)?.parameters.orEmpty().map(::macroParameter),
            resourceKind = parameter.resourceKind)
    val range = Range(Position(0, 0), Position(0, 0))
    val docsByDeclarationId: Map<Long, String> = model.debug?.documents
        ?.associate { it.declaration.value to it.text }
        .orEmpty()
    val nonAddressableFields = declarations.declarations.filterIsInstance<PropertyDeclaration>()
        .filter { it.getter != LibraryAccessor.Simple || it.setter != LibraryAccessor.Simple }
        .mapNotNull { (it.backing as? DeclarationReference.Local)?.target }
        .toSet()
    val symbols = declarations.declarations.mapIndexedNotNull { index, declaration ->
        val common = declaration.common
        if (common.access == DeclarationAccess.PRIVATE &&
            !(declaration is ValueDeclaration && declaration.role == ValueRole.MEMBER) && declaration !is ConstructorDeclaration)
            return@mapIndexedNotNull null
        val owner = common.owner?.let { declarations.declaration(it) }
        val container = owner?.takeUnless { it is NamespaceDeclaration }?.common?.name
        val kind: SymbolKind
        val type: String?
        var params = emptyList<MCFPPFunctionParameter>()
        var contexts = emptyList<MCFPPFunctionParameter>()
        var parents = emptyList<String>()
        var receiver: String? = null
        var name = common.name
        when (declaration) {
            is FunctionDeclaration -> {
                val factory = common.flags and DeclarationFlags.FACTORY != 0L
                kind = if (factory) SymbolKind.Constructor else if (container == null) SymbolKind.Function else SymbolKind.Method
                if (factory) name = container ?: name
                type = typeName(declaration.result)
                params = parameters(declaration.readonly, declaration.normal)
                contexts = parameters(emptyList(), declaration.contexts)
                receiver = declaration.receiver?.let { typeName(it) }
            }
            is MacroDeclaration -> {
                receiver = declaration.binding.receiverType?.let { typeName(it) }
                kind = if (receiver == null) SymbolKind.Function else SymbolKind.Method
                name = declaration.binding.sourceName; type = macroType(declaration.binding.result)
                params = declaration.binding.parameters.map(::macroParameter)
            }
            is CompoundDeclaration -> {
                kind = SymbolKind.Class; type = name
                params = parameters(declaration.readonly, emptyList())
                parents = declaration.parents.mapNotNull { it.type?.let { value -> typeName(value) } }
            }
            is ConstructorDeclaration -> {
                kind = SymbolKind.Constructor; name = container ?: name; type = name
                params = parameters(emptyList(), declaration.normal)
            }
            is ValueDeclaration -> {
                if (declaration.role !in setOf(ValueRole.MEMBER, ValueRole.GLOBAL)) return@mapIndexedNotNull null
                kind = if (container == null) SymbolKind.Variable else SymbolKind.Field
                type = valueType(declaration)
            }
            is EnumDeclaration -> { kind = SymbolKind.Enum; type = name }
            is EnumMemberDeclaration -> {
                kind = SymbolKind.EnumMember
                type = container?.let { qualifiedEnumMember(declarations.environment(common.environment).namespace, it, name) }
            }
            is TypeAliasDeclaration -> { kind = SymbolKind.TypeParameter; type = typeName(declaration.target) }
            is AnnotationProviderDeclaration -> { kind = SymbolKind.Class; type = name }
            else -> return@mapIndexedNotNull null
        }
        val detail = if (declaration is EnumMemberDeclaration) {
            val data = model.tables.constant(declaration.data) as? ConstantValue.Nbt
            data?.let { "$container.$name = ${it.snbt} (ordinal ${declaration.ordinal})" }
        } else (declaration as? CompoundDeclaration)?.typeAs?.let(::typeName) ?: type
        val enumDataType = when (declaration) {
            is EnumMemberDeclaration -> declaration.dataType?.let { typeName(it) }
            is EnumDeclaration -> enumDataUnion(declaration.members.map {
                (declarations.declaration(it) as? EnumMemberDeclaration)?.dataType?.let { typeName(it) }
            })
            else -> null
        }
        val native = when (declaration) {
            is FunctionDeclaration -> declaration.native
            is MacroDeclaration -> declaration.binding.native
            else -> null
        }
        val sourceDeclaration = native?.takeIf { standard }?.let { MCFPPValueMembers.declaration(it, name) }
        MCFPPSymbol(uri = sourceDeclaration?.uri ?: uri, name = name, kind = kind,
            range = sourceDeclaration?.range ?: range, detail = detail, typeName = type,
            containerName = container, topLevel = container == null, namespaceName = declarations.environment(common.environment).namespace,
            isExternal = true, isStdlib = standard, parameters = params, contextParameters = contexts, receiverType = receiver, superTypes = parents,
            isStatic = declaration is EnumMemberDeclaration || common.flags and DeclarationFlags.STATIC != 0L,
            isReadOnly = declaration is EnumMemberDeclaration ||
                declaration is ValueDeclaration && declaration.storage == ValueStorage.CONST,
            isAddressable = DeclarationId(index.toLong() + 1) !in nonAddressableFields,
            typePredicate = (declaration as? FunctionDeclaration)?.typePredicate?.let { predicate ->
                params.filterNot { it.isReadOnly }.getOrNull(predicate.parameter)?.name
                    ?.let { MCFPPTypePredicate(it, typeName(predicate.target)) }
            },
            isRuntimeValue = (declaration as? ValueDeclaration)?.storage == ValueStorage.EXTERNAL,
            accessModifier = when (common.access) {
                DeclarationAccess.PRIVATE -> MCFPPAccessModifier.PRIVATE
                DeclarationAccess.PROTECTED -> MCFPPAccessModifier.PROTECTED
                else -> MCFPPAccessModifier.PUBLIC
            },
            isDataTemplate = declaration is CompoundDeclaration && declaration.category == CompoundCategory.DATA && common.flags and DeclarationFlags.ENTITY == 0L,
            isAbstract = common.flags and DeclarationFlags.ABSTRACT != 0L,
            isFinal = common.flags and DeclarationFlags.FINAL != 0L,
            isNative = native != null,
            nativeImplementation = native?.let { sources?.implementation(it) ?: MCFPPValueMembers.implementation(it) },
            isMacro = declaration is MacroDeclaration,
            typeParameters = (declaration as? MacroDeclaration)?.binding?.genericParameters?.map { it.name }.orEmpty(),
            initializer = if (declaration is ValueDeclaration && (declaration.defaultBody != null || declaration.frozen != null)) "<library default>" else null,
            isEntityTemplate = declaration is CompoundDeclaration && common.flags and DeclarationFlags.ENTITY != 0L,
            isEntityMember = common.flags and DeclarationFlags.ENTITY != 0L,
            enumDataType = enumDataType,
            documentation = docsByDeclarationId[index + 1L])
    }
    return symbols + symbols.filter { it.kind == SymbolKind.Constructor }.map {
        it.copy(name = "new", kind = SymbolKind.Method, isStatic = true)
    }
}

/** Project a named specialization without evaluating readonly expressions in the editor. */
private fun dependentTypeName(
    model: LibraryModel,
    node: SemanticNode,
    qualifiedName: (DeclarationReference) -> String,
    depth: Int = 0,
): String? {
    if (depth >= 24) return null
    fun render(child: SemanticNode) = dependentTypeName(model, child, qualifiedName, depth + 1)
    fun name(use: NameUse): String = when (use) {
        is NameUse.Local -> model.declarations.declaration(use.target).common.name
        is NameUse.Declaration -> qualifiedName(use.target)
        is NameUse.Lookup -> use.candidates.singleOrNull()?.let(qualifiedName)
            ?: use.namespace?.let { "$it:${use.name}" } ?: use.name
    }
    return when (node) {
        is TypeSyntax.Name -> name(node.use)
        is TypeSyntax.Apply -> {
            val base = render(node.base) ?: return null
            val arguments = node.readonly.map { render(it) ?: return null }
            arguments.joinToString(", ", "$base<", ">")
        }
        is Expression.Name -> name(node.use)
        is Expression.TypeValue -> render(node.type)
        is Expression.Group -> node.value?.let(::render)
        else -> null
    }
}

private fun renderLibraryLiteral(base: String, value: ConstantValue): String = when (value) {
    is ConstantValue.Text -> if (base == "string") ScalarTypeLiteral.quote(value.value)
        else qualifiedEnumMember(base.substringBeforeLast(':', ""), base.substringAfterLast(':'), value.value)
    is ConstantValue.Bool -> value.value.toString()
    is ConstantValue.Integral -> value.value.toString() + when (base) {
        "byte" -> "b"
        "short" -> "s"
        "long" -> "L"
        else -> ""
    }
    is ConstantValue.FloatBits -> Float.fromBits(value.bits).toString() + "f"
    is ConstantValue.DoubleBits -> Double.fromBits(value.bits).toString() + "d"
    else -> base
}
