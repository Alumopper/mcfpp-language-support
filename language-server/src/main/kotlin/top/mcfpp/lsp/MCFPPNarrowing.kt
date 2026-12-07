package top.mcfpp.lsp

import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.Token
import org.antlr.v4.runtime.tree.ParseTree
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.SymbolKind
import top.mcfpp.antlr.mcfppParser as P
import top.mcfpp.antlr.mcfppParserBaseVisitor
import top.mcfpp.library.model.MacroParameterMode
import top.mcfpp.syntax.IdentifierSyntax
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/** Literal contracts proven for local storage reads along the source control flow. */
class MCFPPNarrowing internal constructor(
    private val document: MCFPPDocumentAnalysis,
    private val globals: List<MCFPPSymbol>,
    private val resolveLocal: (String, Position) -> MCFPPSymbol?,
    private val resolveGlobal: (String, Position) -> MCFPPSymbol?,
    private val resolveImportedType: (String) -> String,
    private val enumOwner: (String) -> MCFPPSymbol? = { type ->
        globals.firstOrNull { it.kind == SymbolKind.Enum && it.name == resolveImportedType(type) }
    },
    private val membersOf: (MCFPPSymbol) -> List<MCFPPSymbol> = { owner ->
        globals.filter { it.kind == SymbolKind.EnumMember && it.containerName == owner.name && it.uri == owner.uri }
    },
) {
    private data class Read(val symbol: MCFPPSymbol, val type: String)
    private val callables by lazy { globals.filter { it.kind in CALLABLE_SYMBOL_KINDS }.groupBy { it.name } }
    private val schema by lazy { MCFPPTemplateLiterals(globals, resolveImportedType) { _, _ -> true } }
    private val inferredPredicates = ConcurrentHashMap<MCFPPSymbol, Optional<MCFPPTypePredicate>>()
    internal fun predicate(symbol: MCFPPSymbol): MCFPPTypePredicate? {
        symbol.typePredicate?.let { return it.takeIf { predicateProblem(symbol, it) == null } }
        val comparison = symbol.predicateComparison ?: return null
        return inferredPredicates.computeIfAbsent(symbol) {
            val type = symbol.parameters.firstOrNull { it.name == comparison.parameter && !it.isReadOnly }?.typeName
            Optional.ofNullable(type?.let { MCFPPTypePredicates.infer(comparison, it, ::predicateFieldType) })
        }.orElse(null)
    }

    internal fun predicateDiagnostics(): List<Diagnostic> = document.symbols.mapNotNull { symbol ->
        val predicate = symbol.typePredicate ?: return@mapNotNull null
        predicateProblem(symbol, predicate)?.let { Diagnostic(symbol.selectionRange, it, DiagnosticSeverity.Error, "mcfpp") }
    }

    private fun predicateProblem(symbol: MCFPPSymbol, predicate: MCFPPTypePredicate): String? {
        val parameter = symbol.parameters.firstOrNull { !it.isReadOnly && it.name == predicate.parameter }
            ?: return "Type predicate subject '${predicate.parameter}' must name an ordinary parameter"
        val target = predicate.target
        val source = parameter.typeName
        if (knownPredicateDomain(target) && knownPredicateDomain(source) && !isPredicateSubtype(target, source))
            return "Type predicate target '$target' must be a subtype of parameter type '$source'"
        return null
    }

    private fun knownPredicateDomain(type: String): Boolean = parts(type).all {
        MCFPPLiteralTypes.scalar(it) != null || it in predicatePrimitives || fields(it) != null
    }

    internal fun fieldType(owner: String, name: String, storageOnly: Boolean = false): String? =
        fields(owner)?.firstOrNull { it.name == name && (!storageOnly || it.isAddressable) }?.typeName

    private fun predicateFieldType(owner: String, name: String): String? = fieldType(owner, name, storageOnly = true)

    private fun fields(owner: String): List<MCFPPSymbol>? = synchronized(schema) { schema.fields(owner) }

    internal fun isPredicateSubtype(actual: String, expected: String): Boolean = subtype(actual, expected, hashSetOf())

    private fun subtype(actual: String, expected: String, active: MutableSet<Pair<String, String>>): Boolean {
        if (MCFPPTypePredicates.sameType(actual, expected) || expected in setOf("any", "object") || actual == "never") return true
        if (sameBase(resolveImportedType(actual), resolveImportedType(expected)) || contains(expected, actual)) return true
        if (!active.add(actual to expected)) return true
        try {
            val union = MCFPPLiteralTypes.union(actual)
            if (union.isNotEmpty()) return union.all { subtype(it, expected, active) }
            val targets = MCFPPLiteralTypes.union(expected)
            if (targets.isNotEmpty()) return targets.any { subtype(actual, it, active) }
            val required = fields(expected) ?: return false
            val supplied = fields(actual)?.associateBy { it.name } ?: return false
            return required.all { target ->
                val type = target.typeName ?: return@all false
                val source = supplied[target.name]?.typeName ?: return@all type.endsWith('?')
                (!source.endsWith('?') || type.endsWith('?')) &&
                    subtype(source.removeSuffix("?"), type.removeSuffix("?"), active)
            }
        } finally { active.remove(actual to expected) }
    }

    internal fun filterResult(owner: String, arguments: List<ParserRuleContext>, expected: String?, position: Position): String? {
        val element = filterElementType(owner) ?: return null
        val expression = arguments.singleOrNull() ?: return null
        val callback = directInlineLambda(expression)
        val target = if (callback != null) {
            val (_, comparison) = MCFPPTypePredicates.lambda(callback) ?: return null
            val formal = MCFPPBuiltinCallInference.bindings(callback, listOf(element))?.get(comparison.parameter) ?: return null
            if (!isPredicateSubtype(element, formal)) return null
            MCFPPTypePredicates.infer(comparison, formal, ::predicateFieldType)?.target
        } else {
            val reference = variable(expression)?.Identifier()?.text?.let(IdentifierSyntax::canonicalName) ?: return null
            if (resolveLocal(reference, position)?.kind?.let { it !in CALLABLE_SYMBOL_KINDS } == true) return null
            val symbols = namedCallables(reference, null).mapNotNull { symbol ->
                val formal = symbol.parameters.filterNot { it.isReadOnly }.singleOrNull() ?: return@mapNotNull null
                symbol.takeIf { it.kind == SymbolKind.Function && it.typeName == "bool" && symbol.parameters.none { it.isReadOnly } &&
                    symbol.contextParameters.isEmpty() && isPredicateSubtype(element, formal.typeName) }
            }
            val exact = symbols.filter { MCFPPTypePredicates.sameType(it.parameters.single().typeName, element) }
            val selected = exact.ifEmpty { symbols }.singleOrNull() ?: return null
            predicate(selected)?.target
        } ?: return null
        val broad = "list<$element>"
        if (expected != null && MCFPPTypePredicates.sameType(expected, broad)) return broad
        return "list<${matchingType(element, target)}>"
    }

    private fun matchingType(current: String, target: String): String = when {
        isPredicateSubtype(current, target) -> current
        isPredicateSubtype(target, current) || current in setOf("any", "object") -> target
        fields(current) != null && fields(target) != null -> "($current & $target)"
        else -> MCFPPLiteralTypes.formatUnion(parts(current).filter { isPredicateSubtype(it, target) }) ?: current
    }
    private val reads by lazy {
        val collector = Collector()
        document.compilationUnit?.let(collector::visit)
        collector.reads
    }
    internal fun typeAt(symbol: MCFPPSymbol, position: Position): String? {
        if (symbol.uri != document.uri || symbol.topLevel || symbol.kind != SymbolKind.Variable) return null
        return reads[position]?.takeIf { it.symbol == symbol }?.type
    }

    private data class Flow(val types: Map<MCFPPSymbol, String> = emptyMap(), val writes: Set<MCFPPSymbol> = emptySet()) {
        fun invalidate(symbols: Collection<MCFPPSymbol>, trackWrites: Boolean): Flow =
            if (symbols.isEmpty()) this else Flow(types - symbols.toSet(), if (trackWrites) writes + symbols else writes)

        fun assume(facts: Map<MCFPPSymbol, List<String>>): Flow = copy(types = types + facts.mapNotNull { (symbol, types) ->
            MCFPPLiteralTypes.formatUnion(types)?.let { symbol to it }
        })
    }
    private data class Facts(
        val yes: Map<MCFPPSymbol, List<String>> = emptyMap(),
        val no: Map<MCFPPSymbol, List<String>> = emptyMap(),
    ) {
        fun negated() = Facts(no, yes)
    }

    private inner class Collector : mcfppParserBaseVisitor<Unit>() {
        val reads = HashMap<Position, Read>()
        private var flow = Flow()
        private var writeTracking = 0

        private fun trackWrites(visit: () -> Unit) {
            writeTracking++
            try { visit() } finally {
                if (--writeTracking == 0 && flow.writes.isNotEmpty()) flow = flow.copy(writes = emptySet())
            }
        }

        private fun invalidate(symbols: Collection<MCFPPSymbol>) {
            flow = flow.invalidate(symbols, writeTracking > 0)
        }

        override fun visitCurlBlock(ctx: P.CurlBlockContext) {
            val isolated = ctx.parent !is P.BlockContext
            val before = flow
            if (isolated) flow = Flow()
            try { super.visitCurlBlock(ctx) } finally { if (isolated) flow = before }
        }

        override fun visitVarWithSuffix(ctx: P.VarWithSuffixContext) {
            if (flow.types.isNotEmpty()) {
                val token = ctx.Identifier()?.symbol
                if (token != null) {
                    val at = position(token)
                    local(ctx)?.let { symbol -> flow.types[symbol]?.let { reads[at] = Read(symbol, it) } }
                }
            }
            super.visitVarWithSuffix(ctx)
        }

        override fun visitStatementExpression(ctx: P.StatementExpressionContext) {
            val destination = ctx.varWithSelector() ?: return super.visitStatementExpression(ctx)
            val root = assignmentRoot(destination) ?: return super.visitStatementExpression(ctx)
            val target = local(root) ?: return super.visitStatementExpression(ctx)
            // Selecting a field or element reads its receiver before writing to it.
            if (destination.selector().isNotEmpty() || root.identifierSuffix().isNotEmpty()) visit(destination)
            ctx.expression()?.let(::visit)
            invalidate(listOf(target))
        }

        override fun visitFunctionCall(ctx: P.FunctionCallContext) {
            super.visitFunctionCall(ctx)
            if (writeTracking > 0 || flow.types.isNotEmpty()) invalidate(referenceWrites(ctx))
        }

        override fun visitIfStatement(ctx: P.IfStatementContext) {
            val choices = listOf(ctx.conditionExpression() to ctx.block()) +
                ctx.elseIfStatement().map { it.conditionExpression() to it.block() }
            fun branch(index: Int): Boolean {
                val choice = choices.getOrNull(index)
                if (choice == null) {
                    val fallback = ctx.elseStatement()?.block() ?: return true
                    visit(fallback)
                    return !exits(fallback)
                }
                val (condition, body) = choice
                val earlierWrites = flow.writes
                flow = flow.copy(writes = emptySet())
                condition?.let(::visit)
                val assumptions = facts(condition, flow)
                val entry = flow.copy(writes = earlierWrites + flow.writes)
                flow = entry.copy(writes = emptySet()).assume(assumptions.yes)
                body?.let(::visit)
                val yes = flow.takeUnless { body != null && exits(body) }
                flow = entry.copy(writes = emptySet()).assume(assumptions.no)
                val no = if (branch(index + 1)) flow else null
                val exits = listOfNotNull(yes, no)
                val writes = exits.flatMapTo(hashSetOf()) { it.writes }
                flow = Flow(exits.singleOrNull()?.types ?: (entry.types - writes), entry.writes + writes)
                return exits.isNotEmpty()
            }
            trackWrites { branch(0) }
        }

        override fun visitConditionalAndExpression(ctx: P.ConditionalAndExpressionContext) =
            logical(ctx.equalityExpression(), conjunction = true)

        override fun visitConditionalOrExpression(ctx: P.ConditionalOrExpressionContext) =
            logical(ctx.conditionalAndExpression(), conjunction = false)

        private fun logical(operands: List<ParserRuleContext>, conjunction: Boolean) {
            if (operands.size == 1) {
                visit(operands[0])
                return
            }
            trackWrites {
                val entry = flow
                val writes = hashSetOf<MCFPPSymbol>()
                for ((index, operand) in operands.withIndex()) {
                    flow = flow.copy(writes = emptySet())
                    visit(operand)
                    writes.addAll(flow.writes)
                    if (index < operands.lastIndex) {
                        val assumptions = facts(operand, flow)
                        flow = flow.assume(if (conjunction) assumptions.yes else assumptions.no)
                    }
                }
                flow = entry.invalidate(writes, true)
            }
        }

        override fun visitWhileStatement(ctx: P.WhileStatementContext) = loop(ctx) { super.visitWhileStatement(ctx) }
        override fun visitDoWhileStatement(ctx: P.DoWhileStatementContext) = loop(ctx) { super.visitDoWhileStatement(ctx) }
        override fun visitForeachStatement(ctx: P.ForeachStatementContext) = loop(ctx) { super.visitForeachStatement(ctx) }

        private fun loop(ctx: ParserRuleContext, visit: () -> Unit) {
            if (flow.types.isNotEmpty()) {
                val targets = hashSetOf<MCFPPSymbol>()
                fun collect(node: ParseTree) {
                    when (node) {
                        is P.StatementExpressionContext -> assignmentRoot(node.varWithSelector())?.let(::local)?.let(targets::add)
                        is P.FunctionCallContext -> targets.addAll(referenceWrites(node))
                    }
                    children(node).forEach(::collect)
                }
                collect(ctx)
                invalidate(targets)
            }
            val entry = flow
            flow = flow.copy(writes = emptySet())
            visit()
            flow = entry.invalidate(flow.writes, writeTracking > 0)
        }
    }

    private fun facts(node: ParseTree?, flow: Flow): Facts = when (node) {
        is P.FunctionCallContext -> guard(node, flow)
        is P.VarWithSelectorContext -> if (node.selector().isEmpty()) facts(node.jvmAccessExpression(), flow)
            else memberGuard(node, flow)
        is P.ConditionalAndExpressionContext -> node.equalityExpression().map { facts(it, flow) }
            .reduceOrNull { left, right -> Facts(intersect(left.yes, right.yes), union(left.no, right.no)) } ?: Facts()
        is P.ConditionalOrExpressionContext -> node.conditionalAndExpression().map { facts(it, flow) }
            .reduceOrNull { left, right -> Facts(union(left.yes, right.yes), intersect(left.no, right.no)) } ?: Facts()
        is P.EqualityExpressionContext -> when (node.op.singleOrNull()?.text) {
            "==", "!=" -> node.relationalExpression().takeIf { it.size == 2 }?.let { (left, right) ->
                val first = compare(left, right, flow)
                val second = compare(right, left, flow)
                val combined = Facts(first.yes + second.yes, first.no + second.no)
                if (node.op.single().text == "==") combined else combined.negated()
            } ?: Facts()
            else -> facts(children(node).singleOrNull(), flow)
        }
        is P.UnaryExpressionContext -> if (node.EXCL() != null) facts(node.unaryExpression(), flow).negated()
            else facts(node.rightVarExpression(), flow)
        is P.ConditionExpressionContext, is P.ExpressionContext, is P.CommonBinaryOperatorExpressionContext,
        is P.RelationalExpressionContext, is P.ElvisExpressionContext, is P.AdditiveExpressionContext,
        is P.MultiplicativeExpressionContext, is P.CastExpressionContext, is P.RightVarExpressionContext,
        is P.JvmAccessExpressionContext, is P.PropertyOperatorContext,
        is P.PrimaryContext, is P.VarContext, is P.BucketExpressionContext -> facts(children(node).singleOrNull(), flow)
        else -> Facts()
    }

    private fun guard(call: P.FunctionCallContext, flow: Flow): Facts {
        val name = call.namespaceID()?.Identifier()?.text?.let(IdentifierSyntax::canonicalName) ?: return Facts()
        if (call.namespaceID().namespacePath() == null &&
            resolveLocal(name, position(call.start))?.kind?.let { it !in CALLABLE_SYMBOL_KINDS } == true) return Facts()
        return guard(call, flow, candidates(call).filter { it.kind == SymbolKind.Function })
    }

    private fun memberGuard(chain: P.VarWithSelectorContext, flow: Flow): Facts {
        val selectors = chain.selector()
        val call = selectors.last().takeIf { it.DOT() != null }?.`var`()?.functionCall() ?: return Facts()
        val name = call.namespaceID()?.Identifier()?.text?.let(IdentifierSyntax::canonicalName) ?: return Facts()
        val base = variable(chain.jvmAccessExpression()) ?: return Facts()
        val symbol = local(base) ?: return Facts()
        val receiver = flow.types[symbol] ?: declaredType(symbol, position(chain.start)) ?: return Facts()
        val owner = memberPathType(receiver, selectors.dropLast(1)) ?: return Facts()
        val members = synchronized(schema) { schema.members(owner) }.orEmpty().filter { it.name == name && it.kind == SymbolKind.Method }
        val extensions = callables[name].orEmpty().filter { it.receiverType?.let { receiver -> isPredicateSubtype(owner, receiver) } == true }
        return guard(call, flow, (members + extensions).distinct())
    }

    private fun guard(call: P.FunctionCallContext, flow: Flow, overloads: List<MCFPPSymbol>): Facts {
        if (overloads.none { it.typePredicate != null || it.predicateComparison != null }) return Facts()
        val arguments = call.callArgumentNodes()
        val names = call.arguments()?.normalArgs().argumentNodeNames()
        val explicit = call.arguments()?.readOnlyArgs()?.expressionList()?.expression().orEmpty().map { it.text }
        val candidates = overloads.map { MCFPPValueMembers.substitute(it, typeParameterSubstitutions(it, explicit)) }.filter { function ->
            val normal = function.parameters.filterNot { it.isReadOnly }
            if (arguments.size !in normal.count { !it.hasDefault }..normal.size) return@filter false
            arguments.withIndex().all { (index, node) ->
                val parameter = names.getOrNull(index)?.let { name -> normal.firstOrNull { it.name == name } }
                    ?: normal.getOrNull(index) ?: return@all false
                val actual = variable(node)?.let(::local)?.let { flow.types[it] ?: declaredType(it, position(node.start)) }
                    ?: identity(node.text, position(node.start))
                actual == null || isPredicateSubtype(actual, parameter.typeName)
            }
        }
        val selected = candidates.singleOrNull() ?: return Facts()
        val predicate = predicate(selected) ?: return Facts()
        val index = selected.parameters.filterNot { it.isReadOnly }.indexOfFirst { it.name == predicate.parameter }
        val named = names.indexOf(predicate.parameter)
        val argument = arguments.getOrNull(if (named >= 0) named else index)?.takeIf { named >= 0 || names.getOrNull(index) == null }
            ?: return Facts()
        val symbol = variable(argument)?.let(::local)?.takeUnless { it.topLevel || it in flow.writes } ?: return Facts()
        val current = flow.types[symbol] ?: declaredType(symbol, position(argument.start)) ?: return Facts()
        val target = predicate.target
        val yes = parts(matchingType(current, target))
        val no = parts(current).filterNot { isPredicateSubtype(it, target) }.flatMap { subtract(it, target) }
        fun changed(types: List<String>) = if (types == parts(current)) emptyMap() else mapOf(symbol to types)
        return Facts(changed(yes), changed(no))
    }

    private fun compare(subject: ParserRuleContext, target: ParserRuleContext, flow: Flow): Facts {
        val symbol = variable(subject)?.let(::local)?.takeUnless { it.topLevel || it in flow.writes } ?: return Facts()
        val at = position(subject.start)
        val current = flow.types[symbol] ?: declaredType(symbol, at) ?: return Facts()
        if (current.endsWith('?')) return Facts()
        val literal = identity(target.text, position(target.start)) ?: return Facts()
        val type = base(literal)
        if (type == "float" && document.targetVersion != "26.3" ||
            type in setOf("float", "double") && literal.dropLast(1).toDoubleOrNull() == 0.0) return Facts()
        val domain = parts(current)
        val bases = domain.map(::base)
        if (bases.distinct().size == 1 && !sameBase(bases.first(), type)) return Facts()
        if (bases.any { !sameBase(it, type) && !disjointTags(it, type) }) return Facts()
        val equal = domain.mapNotNull { intersection(it, literal) }.distinct()
        val unequal = domain.flatMap { subtract(it, literal) }.distinct()
        fun changed(types: List<String>): Map<MCFPPSymbol, List<String>> =
            if (types == domain) emptyMap() else mapOf(symbol to types)
        return Facts(changed(equal), changed(unequal))
    }

    private fun declaredType(symbol: MCFPPSymbol, at: Position, seen: Set<MCFPPSymbol> = emptySet()): String? {
        if (symbol in seen) return null
        val declared = symbol.typeName ?: symbol.initializer?.let { raw ->
            val source = raw.trim()
            val initializerAt = symbol.initializerStart ?: symbol.range.start
            val referent = sourceIdentifier(source)?.let { name ->
                resolveLocal(name, initializerAt) ?: resolveGlobal(name, initializerAt)
            }
            val inferred = identity(source, initializerAt)
                ?: referent?.let { declaredType(it, initializerAt, seen + symbol) }
                ?: document.expressionAt(initializerAt, source)?.let { expression ->
                    bareCall(expression)?.let { call ->
                        candidates(call).mapNotNull(MCFPPSymbol::typeName).distinct().singleOrNull()
                    } ?: initializerMemberType(expression, seen + symbol)
                }
            inferred?.let { if (symbol.isReadOnly) it else base(it) }
        } ?: return null
        if (sourceIdentifier(declared) == null) return declared
        val definition = resolveGlobal(declared, at)
        return if (definition?.topLevel == true && definition.kind == SymbolKind.TypeParameter)
            definition.typeName ?: declared else declared
    }

    private fun initializerMemberType(expression: P.ExpressionContext, seen: Set<MCFPPSymbol>): String? {
        val chain = MCFPPTypePredicates.single<P.VarWithSelectorContext>(expression)
            ?.takeIf { it.selector().isNotEmpty() } ?: return null
        val root = variable(chain.jvmAccessExpression())?.Identifier()?.symbol ?: return null
        val name = IdentifierSyntax.canonicalName(root.text)
        val at = position(root)
        val owner = resolveLocal(name, at) ?: resolveGlobal(name, at) ?: return null
        val type = declaredType(owner, at, seen) ?: return null
        return memberPathType(type, chain.selector())
    }

    private fun memberPathType(type: String, selectors: List<P.SelectorContext>): String? {
        var owner = type
        for (selector in selectors) {
            val field = selector.takeIf { it.DOT() != null }?.`var`()?.varWithSuffix()
                ?.takeIf { it.identifierSuffix().isEmpty() }?.Identifier()?.text ?: return null
            owner = fieldType(owner, IdentifierSyntax.canonicalName(field)) ?: return null
        }
        return owner
    }

    private fun identity(source: String, at: Position, seen: Set<MCFPPSymbol> = emptySet()): String? {
        val text = source.trim()
        MCFPPLiteralTypes.valueScalar(text)?.let { return it.canonical }
        if (text.startsWith('(') && text.endsWith(')')) return identity(text.substring(1, text.lastIndex), at, seen)
        MCFPPLiteralTypes.enumMember(text)?.let { (owner, member) ->
            return text.takeIf { enumMembers(owner).any { it.name == member } }
        }
        val name = sourceIdentifier(text) ?: return null
        val symbol = (resolveLocal(name, at) ?: resolveGlobal(name, at))?.takeIf { it.isReadOnly && it !in seen } ?: return null
        return symbol.initializer?.let { identity(it, symbol.initializerStart ?: symbol.range.start, seen + symbol) }
    }

    private fun enumMembers(type: String): List<MCFPPSymbol> = enumOwner(type)?.let(membersOf).orEmpty()

    private fun parts(type: String): List<String> = MCFPPLiteralTypes.union(type).ifEmpty { listOf(type) }

    private fun base(type: String): String = MCFPPLiteralTypes.scalar(type)?.primitive ?: MCFPPLiteralTypes.enumMember(type)?.first ?: type

    private fun sameBase(left: String, right: String): Boolean = left == right || enumOwner(left)?.let { it == enumOwner(right) } == true

    private fun sameAtom(left: String, right: String): Boolean {
        if (left == right) return true
        val leftLiteral = MCFPPLiteralTypes.scalar(left)
        if (leftLiteral != null) return leftLiteral.canonical == MCFPPLiteralTypes.scalar(right)?.canonical
        val (owner, name) = MCFPPLiteralTypes.enumMember(left) ?: return false
        val (otherOwner, otherName) = MCFPPLiteralTypes.enumMember(right) ?: return false
        return name == otherName && sameBase(owner, otherOwner)
    }

    private fun contains(container: String, atom: String): Boolean = sameAtom(container, atom) ||
        (base(container) == container && base(atom) != atom && sameBase(container, base(atom)))

    private fun intersection(left: String, right: String): String? = when {
        contains(left, right) -> right
        contains(right, left) -> left
        else -> null
    }

    private fun subtract(container: String, literal: String): List<String> = when {
        sameAtom(container, literal) -> emptyList()
        !contains(container, literal) -> listOf(container)
        container == "bool" -> listOf((literal == "false").toString())
        else -> enumMembers(container).takeIf { it.isNotEmpty() }?.map { "$container.${IdentifierSyntax.sourceSpelling(it.name)}" }
            ?.filterNot { sameAtom(it, literal) } ?: listOf(container)
    }

    private fun disjointTags(left: String, right: String): Boolean {
        val first = tags(left)
        val second = tags(right)
        return first != null && second != null && first.none { it in second }
    }

    private fun scalarTag(type: String): String? = when (type) {
        "bool", "byte" -> "byte"
        "float" -> if (document.targetVersion == "26.3") "float" else "compound"
        "string", "int", "short", "long", "double" -> type
        else -> null
    }

    private fun tags(type: String): Set<String>? = scalarTag(type)?.let(::setOf)
        ?: enumMembers(type).takeIf { it.isNotEmpty() }?.mapTo(hashSetOf()) { scalarTag(it.enumDataType.orEmpty()) ?: return null }

    private fun intersect(left: Map<MCFPPSymbol, List<String>>, right: Map<MCFPPSymbol, List<String>>) =
        (left + right).mapValues { (key, value) ->
            if (key !in left || key !in right) value
            else left.getValue(key).flatMap { first -> right.getValue(key).mapNotNull { intersection(first, it) } }.distinct()
        }

    private fun union(left: Map<MCFPPSymbol, List<String>>, right: Map<MCFPPSymbol, List<String>>) =
        (left.keys intersect right.keys).associateWith { key ->
            val candidates = (left.getValue(key) + right.getValue(key)).distinct()
            candidates.filter { atom -> candidates.none { other -> other != atom && contains(other, atom) && !contains(atom, other) } }
        }

    private fun referenceWrites(call: P.FunctionCallContext): Set<MCFPPSymbol> {
        val refs = candidates(call).filter { it.parameters.any { p -> p.macroMode == MacroParameterMode.REF } }
        if (refs.isEmpty()) return emptySet()
        val normal = call.arguments()?.normalArgs()
        val names = normal.argumentNodeNames()
        return call.callArgumentNodes().mapIndexedNotNullTo(hashSetOf()) { index, node ->
            val name = names.getOrNull(index)
            val canWrite = refs.any { candidate ->
                val parameters = candidate.parameters.filterNot { it.isReadOnly }
                val param = if (name == null) parameters.getOrNull(index) else parameters.firstOrNull { it.name == name }
                param?.macroMode == MacroParameterMode.REF
            }
            if (canWrite) assignmentRoot(node)?.let(::local) else null
        }
    }

    private fun candidates(call: P.FunctionCallContext): List<MCFPPSymbol> {
        val syntax = call.namespaceID() ?: return emptyList()
        val name = syntax.Identifier()?.text?.let(IdentifierSyntax::canonicalName) ?: return emptyList()
        val namespace = syntax.namespacePath()?.text?.let { resolveNamespaceQualifier(document, it) }
        val positional = call.callArgumentNodes().size
        return namedCallables(name, namespace).filter { candidate ->
            val parameters = candidate.parameters.filterNot { it.isReadOnly }
            positional in parameters.count { !it.hasDefault }..parameters.size
        }
    }

    private fun namedCallables(name: String, namespace: String?): List<MCFPPSymbol> {
        val alias = document.imports.firstOrNull { namespace == null && it.alias == name }
        return callables[alias?.importedName ?: name].orEmpty().filter {
            (namespace ?: alias?.namespace)?.let { namespace -> it.namespaceName == namespace } != false
        }
    }

    private fun local(variable: P.VarWithSuffixContext): MCFPPSymbol? {
        val token = variable.Identifier()?.symbol ?: return null
        return resolveLocal(IdentifierSyntax.canonicalName(token.text), position(token))?.takeIf { it.kind == SymbolKind.Variable }
    }

    private fun variable(node: ParseTree?): P.VarWithSuffixContext? = bare(node) as? P.VarWithSuffixContext
    private fun assignmentRoot(node: ParseTree?): P.VarWithSuffixContext? =
        MCFPPTypePredicates.single<P.VarWithSelectorContext>(node)?.jvmAccessExpression()?.propertyOperator()?.primary()?.`var`()?.varWithSuffix()
    private fun bareCall(node: ParseTree?): P.FunctionCallContext? = bare(node) as? P.FunctionCallContext
    private fun bare(node: ParseTree?): ParserRuleContext? {
        var current = node
        while (current != null) {
            when (current) {
                is P.VarWithSuffixContext -> return current.takeIf { it.identifierSuffix().isEmpty() }
                is P.FunctionCallContext -> return current
                is P.UnaryExpressionContext -> if (current.rightVarExpression() == null) return null
                is P.VarWithSelectorContext -> if (current.selector().isNotEmpty()) return null
            }
            current = children(current).singleOrNull()
        }
        return null
    }

    private fun children(node: ParseTree) = (0 until node.childCount).mapNotNull { node.getChild(it) as? ParserRuleContext }

    private fun exits(block: P.BlockContext): Boolean =
        (block.curlBlock()?.statement() ?: listOfNotNull(block.statement())).any { statement ->
            statement.returnStatement() != null || statement.controlStatement() != null ||
                statement.ifStatement()?.let { nested ->
                    nested.elseStatement()?.block()?.let(::exits) == true && nested.block()?.let(::exits) == true &&
                        nested.elseIfStatement().all { it.block()?.let(::exits) == true }
                } == true
        }

    private fun position(token: Token) = Position(token.line - 1, token.charPositionInLine)
}

private val predicatePrimitives = setOf("any", "object", "nbt", "string", "bool", "byte", "short", "int", "long", "float", "double")

internal fun filterElementType(type: String?): String? =
    MCFPPLiteralTypes.generic(type)?.takeIf { (container, _) -> container == "list" || container == "ImmutableList" }
        ?.second?.singleOrNull()

internal fun MCFPPWorkspaceView.narrowing(analysis: MCFPPDocumentAnalysis): MCFPPNarrowing {
    val cache = symbolCaches.forDocument(analysis)
    return cache.narrowing ?: MCFPPNarrowing(
        analysis,
        visibleGlobalSymbolsForDocument(analysis),
        { name, position -> resolveLocalSymbol(analysis, name, position) },
        { name, position -> resolveGlobalSymbol(analysis, name, position) },
        { type -> resolveImportedTypeName(analysis, type) ?: type },
        { type -> enumDeclaration(analysis, type) },
        ::enumMembers,
    ).also { cache.narrowing = it }
}

internal fun MCFPPWorkspaceView.narrowedReadType(analysis: MCFPPDocumentAnalysis, symbol: MCFPPSymbol, position: Position): String? =
    if (analysis.compilationUnit == null || symbol.kind != SymbolKind.Variable || symbol.uri != analysis.uri || symbol.topLevel) null
    else narrowing(analysis).typeAt(symbol, position)
