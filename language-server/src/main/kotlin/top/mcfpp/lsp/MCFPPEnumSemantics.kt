package top.mcfpp.lsp

import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.Token
import org.antlr.v4.runtime.tree.ParseTree
import org.antlr.v4.runtime.tree.TerminalNode
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SymbolKind
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.language.EnumProperties
import top.mcfpp.syntax.IdentifierSyntax

internal fun stringLiteralType(source: String): String? {
    if (source.length < 2 || source.first() != source.last() || source.first() !in "\"'") return null
    val lexer = mcfppLexer(CharStreams.fromString(source)).apply { removeErrorListeners() }
    when (lexer.nextToken().type) {
        mcfppLexer.LineString -> return "string"
        mcfppLexer.DOUBLE_QUOTE_OPEN, mcfppLexer.TRIPLE_QUOTE_OPEN -> Unit
        else -> return null
    }
    while (true) {
        when (lexer.nextToken().type) {
            mcfppLexer.MultiLineStrExprStart -> return "text"
            mcfppLexer.DOUBLE_QUOTE_CLOSE, mcfppLexer.TRIPLE_QUOTE_CLOSE -> return "string"
            Token.EOF -> return null
        }
    }
}

internal fun qualifiedEnumMember(namespace: String?, owner: String, member: String): String =
    listOfNotNull(namespace?.takeIf(String::isNotEmpty), IdentifierSyntax.sourceSpelling(owner)).joinToString(":") +
        "." + IdentifierSyntax.sourceSpelling(member)

internal fun enumDataUnion(types: List<String?>): String =
    if (types.isEmpty() || types.any { it == null }) "nbt"
    else MCFPPLiteralTypes.formatUnion(types.filterNotNull()) ?: "nbt"

internal fun MCFPPSymbol.asCallableMember(enum: (String) -> MCFPPSymbol?): MCFPPSymbol? {
    if (kind != SymbolKind.Field && kind != SymbolKind.Property) return null
    val declared = typeName ?: return null
    val signature = MCFPPValueMembers.callbackSignature(declared)
        ?: enum(declared)?.enumDataType?.let(MCFPPValueMembers::callbackSignature)
        ?: return null
    val (arguments, result) = signature
    return copy(parameters = arguments.mapIndexed { index, type -> MCFPPFunctionParameter("arg${index + 1}", type) },
        typeName = result, detail = result)
}

internal fun MCFPPWorkspaceView.enumCallableDiagnostics(document: MCFPPDocumentAnalysis): List<Diagnostic> = buildList {
    val enumerations = document.compilationUnit?.typeDeclaration().orEmpty().mapNotNull { it.declarations()?.enumDeclaration() }
    if (enumerations.isEmpty()) return@buildList
    val visible = visibleGlobalSymbolsForDocument(document).groupBy { it.name }
    for (enumeration in enumerations) for (member in enumeration.enumBody()?.enumMember().orEmpty()) {
        val expression = member.expression() ?: continue
        val name = sourceIdentifier(expression.text) ?: continue
        val start = offsetToPosition(document.analysisText, expression.start.startIndex)
        val end = offsetToPosition(document.analysisText, expression.stop.stopIndex + 1)
        val resolved = resolveGlobalSymbol(document, name, start)
        if (resolved != null && resolved.kind != SymbolKind.Function) continue
        val alias = document.imports.firstOrNull { it.alias == name }
        val candidates = visible[alias?.importedName ?: name].orEmpty().filter {
            it.kind == SymbolKind.Function &&
                if (alias != null) it.namespaceName == alias.namespace else isAccessibleByOriginalName(document, it)
        }.distinctBy(::symbolIdentityKey)
        val message = when {
            candidates.size > 1 -> "Function reference '$name' is overloaded. Use a constant with an explicit function type"
            candidates.singleOrNull()?.parameters?.any { it.isReadOnly } == true ||
                candidates.singleOrNull()?.typeParameters?.isNotEmpty() == true -> "Function reference '$name' requires a concrete signature"
            else -> continue
        }
        add(Diagnostic(Range(start, end), message, DiagnosticSeverity.Error, "mcfpp"))
    }
}

/** Extract enum payload types using declarations in the same parsed source file. */
internal object MCFPPEnumSemantics {
    fun declaredTypePath(node: TerminalNode): String? {
        val parent = node.parent
        val owner = parent.parent as? P.ClassNameContext ?: return null
        return when (parent) {
            is P.NestedClassNameContext -> owner.text.takeIf { owner.nestedClassName().lastOrNull() === parent }
            is P.ClassWithoutNamespaceContext -> owner.namespacePath()?.text?.let { "$it:${parent.text}" }
            else -> null
        }
    }

    fun withDataTypes(data: MCFPPParserSemanticData, compilationUnit: P.CompilationUnitContext): MCFPPParserSemanticData {
        val enums = compilationUnit.typeDeclaration().mapNotNull { it.declarations()?.enumDeclaration() }
        if (enums.isEmpty()) return data
        val inference = Inference(data, compilationUnit, enums)
        fun update(symbol: MCFPPSymbol): MCFPPSymbol {
            val type = when (symbol.kind) {
                SymbolKind.Enum -> inference.enumType(symbol.name)
                SymbolKind.EnumMember -> symbol.containerName?.let { inference.memberType(it, symbol.name) }
                else -> return symbol
            }
            return symbol.copy(enumDataType = type)
        }
        val symbols = data.symbols.map(::update)
        return data.copy(
            symbols = symbols,
            topLevelSymbols = data.topLevelSymbols.map(::update),
            typeMembers = data.typeMembers.mapValues { (_, members) -> members.map(::update) },
            declarationsByName = symbols.groupBy { it.name }
        )
    }

    private class Inference(
        data: MCFPPParserSemanticData,
        unit: P.CompilationUnitContext,
        enums: List<P.EnumDeclarationContext>
    ) {
        private val namespace = unit.namespaceDeclaration()?.namespacePath()?.text
        private val declarations = data.topLevelSymbols.groupBy { it.name }
        private val fields = unit.topStatement()?.statement().orEmpty().mapNotNull { it.fieldDeclaration() }
            .mapNotNull { site -> site.Identifier()?.text?.let { IdentifierSyntax.canonicalName(it) to site } }.toMap()
        private val members = enums.mapNotNull { enumeration ->
            val name = enumeration.Identifier()?.text?.let(IdentifierSyntax::canonicalName) ?: return@mapNotNull null
            name to enumeration.enumBody()?.enumMember().orEmpty().mapNotNull { member ->
                member.Identifier()?.text?.let { IdentifierSyntax.canonicalName(it) to member }
            }.distinctBy { it.first }.toMap()
        }.toMap()
        private val visiting = mutableSetOf<ParseTree>()
        private val inferred = mutableMapOf<ParseTree, String?>()

        fun enumType(owner: String): String = enumDataUnion(members[owner]?.keys.orEmpty().map { memberType(owner, it) })

        fun memberType(owner: String, name: String): String? {
            val member = members[owner]?.get(name) ?: return null
            return inferOnce(member) { member.expression()?.let(::type) ?: if (member.ASSIGNMENT() == null) "string" else null }
        }

        private fun fieldType(name: String): String? {
            val field = fields[name] ?: return null
            return inferOnce(field) { field.type()?.text?.let(::widen) ?: field.expression()?.let(::type) }
        }

        private fun inferOnce(site: ParseTree, infer: () -> String?): String? {
            if (site in inferred) return inferred[site]
            if (visiting.size >= 64 || !visiting.add(site)) return null
            return try {
                infer().also { inferred[site] = it }
            } finally {
                visiting.remove(site)
            }
        }

        private fun type(node: ParseTree): String? = when (node) {
            is P.NbtListContext -> "list<${collectionElement(node.expression().map(::type), "*")}>"
            is P.NbtCompoundContext -> "dict<${collectionElement(node.nbtKeyValuePair().map { pair ->
                pair.expression()?.let(::type) ?: fieldType(IdentifierSyntax.canonicalName(pair.key.text))
            }, "any")}>"
            is P.LiteralTypeContext -> MCFPPLiteralTypes.scalar(node.text)?.primitive
            is P.ValueContext -> valueType(node)
            is P.BucketExpressionContext -> node.expression()?.let(::type)
            is P.VarWithSuffixContext -> node.Identifier()?.text?.let(IdentifierSyntax::canonicalName)?.let { name ->
                fieldType(name) ?: declarations[name].orEmpty().filter { it.kind == SymbolKind.Function }
                    .singleOrNull()?.let { function ->
                        MCFPPFunctionValue(function.parameters, function.typeName ?: "void",
                            function.contextParameters.map { it.typeName }).typeName()
                    }
            }
            is P.VarWithSelectorContext -> selectedType(node)
            is P.FunctionCallContext -> functionType(node)
            is P.CastExpressionContext -> node.type()?.text?.let(::widen) ?: type(node.unaryExpression())
            is P.UnaryExpressionContext -> if (node.EXCL() != null) "bool"
                else (node.unaryExpression() ?: node.rightVarExpression())?.let(::type)
            is P.AdditiveExpressionContext -> arithmetic(node.multiplicativeExpression().map(::type))
            is P.MultiplicativeExpressionContext -> arithmetic(node.castExpression().map(::type))
            is P.EqualityExpressionContext -> if (node.op.isNotEmpty()) "bool" else node.relationalExpression(0)?.let(::type)
            is P.RelationalExpressionContext -> if (node.op.isNotEmpty()) "bool" else node.elvisExpression(0)?.let(::type)
            is P.ConditionalAndExpressionContext -> if (node.op.isNotEmpty()) "bool" else node.equalityExpression(0)?.let(::type)
            is P.ConditionalOrExpressionContext -> if (node.op.isNotEmpty()) "bool" else node.conditionalAndExpression(0)?.let(::type)
            is P.ClassNameContext -> enumPathType(node.text)
                ?: node.classWithoutNamespace()?.text?.let(IdentifierSyntax::canonicalName)?.let { declarations[it] }
                    ?.firstOrNull { it.kind in TYPE_SYMBOL_KINDS }?.let { node.text }
            else -> if (node.childCount == 1) type(node.getChild(0)) else null
        }

        private fun valueType(node: P.ValueContext): String? {
            node.nbtValue()?.let { nbt ->
                nbt.nbtList()?.let { return type(it) }
                nbt.nbtCompound()?.let { return type(it) }
                if (nbt.nbtByteArray() != null) return "bytearray"
                if (nbt.nbtIntArray() != null) return "intarray"
                if (nbt.nbtLongArray() != null) return "longarray"
            }
            return MCFPPLiteralTypes.valueScalar(node.text)?.primitive ?: when {
                node.coordinate() != null -> "pos"
                node.TargetSelector() != null -> "entity"
                else -> stringLiteralType(node.text)
            }
        }

        private fun selectedType(node: P.VarWithSelectorContext): String? {
            val primary = node.jvmAccessExpression()?.propertyOperator()?.primary() ?: return null
            val selectors = node.selector()
            if (selectors.isEmpty()) return type(primary)
            enumPathType(node.text)?.let { return it }
            val owner = type(primary) ?: return null
            return selectors.fold(owner) { receiver, selector ->
                val variable = selector.`var`()
                val name = variable?.varWithSuffix()?.Identifier()?.text ?: variable?.functionCall()?.namespaceID()?.text
                    ?: selector.memberKeyword()?.text ?: return null
                val canonicalName = IdentifierSyntax.canonicalName(name)
                val result = dataMemberType(receiver, canonicalName)
                    ?: MCFPPValueMembers.members(receiver).firstOrNull { it.name == canonicalName }?.typeName
                result?.let(::widen) ?: return null
            }
        }

        private fun dataMemberType(receiver: String, name: String): String? {
            val owner = receiver.substringAfterLast(':')
            if (owner in members) return EnumProperties.type(name, if (name == "data") enumType(owner) else null)
            return declarations[owner]?.firstOrNull { it.kind == SymbolKind.Class }?.let { template ->
                templateFields[template.name]?.get(name)
            }
        }

        private val templateFields = data.typeMembers.mapValues { (_, fields) ->
            fields.filter { it.kind == SymbolKind.Field }.associate { it.name to it.typeName }
        }

        private fun enumPathType(text: String): String? {
            val dataAccess = text.endsWith(".data")
            val (owner, member) = MCFPPLiteralTypes.enumMember(if (dataAccess) text.removeSuffix(".data") else text)
                ?: return null
            if (':' in owner && owner.substringBeforeLast(':') != namespace) return null
            val simple = IdentifierSyntax.canonicalName(owner.substringAfterLast(':'))
            if (member !in members[simple].orEmpty()) return null
            return if (dataAccess) memberType(simple, member) else owner
        }

        private fun functionType(node: P.FunctionCallContext): String? {
            val name = node.namespaceID()?.let { it.text.substringAfterLast(':') }?.let(IdentifierSyntax::canonicalName) ?: return null
            val symbols = declarations[name].orEmpty()
            if (symbols.any { it.kind == SymbolKind.Class }) {
                val readonly = node.arguments()?.readOnlyArgs()?.expressionList()?.expression().orEmpty()
                val base = node.namespaceID().text
                return if (readonly.isEmpty()) base else readonly.joinToString(", ", "$base<", ">") { it.text }
            }
            return symbols.firstOrNull { it.kind == SymbolKind.Function }?.typeName?.let(::widen)
        }

        private fun widen(type: String): String {
            val alternatives = MCFPPLiteralTypes.union(type)
            if (alternatives.size > 1) return MCFPPLiteralTypes.formatUnion(alternatives.map(::widen)) ?: type
            val generic = type.substringBefore('<')
            if (generic in setOf("list", "dict", "map") && type.endsWith('>'))
                return "$generic<${widen(type.substringAfter('<').dropLast(1))}>"
            return MCFPPLiteralTypes.scalar(type)?.primitive ?: enumPathType(type) ?: type
        }
    }

    private val numeric = listOf("byte", "short", "int", "long", "float", "double")
    private fun arithmetic(types: List<String?>): String? = when {
        types.size == 1 -> types.single()
        types.all { it == "string" } -> "string"
        types.all { it in numeric } -> numeric[types.maxOf { numeric.indexOf(it) }.coerceAtLeast(2)]
        else -> null
    }

    private fun collectionElement(types: List<String?>, empty: String): String =
        if (types.isEmpty()) empty else enumDataUnion(types)
}
