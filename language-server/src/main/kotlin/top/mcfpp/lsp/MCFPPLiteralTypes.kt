package top.mcfpp.lsp

import top.mcfpp.language.StructuralTypes
import top.mcfpp.library.syntax.IntegralLiteralSyntax
import top.mcfpp.library.syntax.ScalarTypeLiteral
import top.mcfpp.syntax.IdentifierSyntax

internal object MCFPPLiteralTypes {
    data class Scalar(val primitive: String, val canonical: String)

    private val integral = Regex("(-?[0-9]+)([bBsSlL]?)")
    private val decimal = Regex("(-?[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)([fFdD]?)")
    private const val IDENTIFIER = "(?:[\\p{L}_][\\p{L}\\p{Nd}_]*|\\x60[^\\x60\\r\\n]+\\x60)"
    private val enumMember = Regex("((?:$IDENTIFIER(?:\\.$IDENTIFIER)*:)?$IDENTIFIER)\\.($IDENTIFIER)")

    fun scalar(source: String): Scalar? = parseScalar(source, unsuffixedIsFloat = false)

    fun valueScalar(source: String): Scalar? = parseScalar(source, unsuffixedIsFloat = true)

    private fun parseScalar(source: String, unsuffixedIsFloat: Boolean): Scalar? {
        val text = source.trim()
        if (text == "true" || text == "false") return Scalar("bool", text)
        if (text.startsWith('"') || text.startsWith('\'')) {
            if (!isQuotedLiteral(text)) return null
            val value = runCatching { ScalarTypeLiteral.decodeString(text) }.getOrNull() ?: return null
            return Scalar("string", ScalarTypeLiteral.quote(value))
        }
        integral.matchEntire(text)?.let { match ->
            val suffix = match.groupValues[2].lowercase()
            val kind = when (suffix) {
                "b" -> IntegralLiteralSyntax.Kind.BYTE
                "s" -> IntegralLiteralSyntax.Kind.SHORT
                "l" -> IntegralLiteralSyntax.Kind.LONG
                else -> IntegralLiteralSyntax.Kind.INT
            }
            val value = match.groupValues[1].toLongOrNull()?.takeIf { it in kind.range } ?: return null
            return Scalar(kind.typeName, value.toString() + if (suffix == "l") "L" else suffix)
        }
        val match = decimal.matchEntire(text) ?: return null
        val value = match.groupValues[1]
        val suffix = match.groupValues[2].lowercase()
        return if (suffix == "f" || suffix.isEmpty() && unsuffixedIsFloat) {
            value.toFloatOrNull()?.takeIf(Float::isFinite)?.let { Scalar("float", "${it}f") }
        } else {
            value.toDoubleOrNull()?.takeIf(Double::isFinite)?.let { Scalar("double", "${it}d") }
        }
    }

    fun contextualDecimal(
        source: String,
        expected: String,
        expandAlias: (String) -> String,
        assign: (String, String) -> Boolean,
    ): String? {
        var text = source.trim()
        var negate = false
        while (true) {
            when {
                text.startsWith('(') && text.endsWith(')') -> text = text.substring(1, text.lastIndex).trim()
                text.startsWith('-') && !negate -> {
                    negate = true
                    text = text.drop(1).trimStart()
                }
                else -> break
            }
        }
        if (text.isEmpty() || text.first() !in '0'..'9' || text.none { it in ".eE" }) return null
        val number = if (negate) "-$text" else text
        val match = decimal.matchEntire(number) ?: return null
        if (match.groupValues[2].isNotEmpty()) return null
        val double = scalar(number) ?: return null
        fun matches(type: String, seen: Set<String>): Boolean {
            val target = expandAlias(type.removeSuffix("?").trimEnd())
            return target !in seen && (scalar(target) == double || union(target).any { matches(it, seen + target) })
        }
        // A matching float branch keeps the default value type.
        if (!matches(expected, emptySet()) || assign(expected, valueScalar(number)?.canonical ?: "float")) return null
        return double.canonical
    }

    private fun isQuotedLiteral(text: String): Boolean {
        var index = 1
        while (index < text.length) {
            when (text[index++]) {
                '\\' -> index++
                '$' -> if (text.first() == '"' && text.getOrNull(index) == '{') return false
                text.first() -> return index == text.length
                '\n', '\r' -> return false
            }
        }
        return false
    }

    fun enumMember(text: String): Pair<String, String>? = enumMember.matchEntire(text.trim())?.let {
        it.groupValues[1] to IdentifierSyntax.canonicalName(it.groupValues[2])
    }

    fun union(type: String): List<String> = StructuralTypes.components(type, '|')

    fun formatUnion(types: Iterable<String>): String? {
        val parts = types.flatMap { union(it).ifEmpty { listOf(it) } }.distinct()
        return when (parts.size) {
            0 -> null
            1 -> parts.first()
            else -> parts.joinToString(" | ", "(", ")")
        }
    }

    fun memberOwner(type: String): String? {
        val members = union(type)
        if (members.isNotEmpty()) {
            return members.map { memberOwner(it) ?: it }.distinct().singleOrNull()
        }
        return scalar(type)?.primitive ?: enumMember(type)?.first
    }

    fun widen(type: String): String = scalar(type)?.primitive ?: enumMember(type)?.first ?: type

    fun values(type: String): List<String> = union(type).ifEmpty { listOf(type.trim().removeSuffix("?")) }
        .mapNotNull { scalar(it)?.canonical ?: it.takeIf { spelling -> enumMember(spelling) != null } }

    fun diagnosticType(expected: String, actual: String?): String =
        if (actual == null) "unknown" else if (values(expected).isEmpty()) scalar(actual)?.primitive ?: actual else actual

    fun foldedInt(operands: List<String>, operators: List<String>): String? {
        if (operands.size != operators.size + 1) return null
        val values = operands.map { it.toIntOrNull() ?: return null }
        return operators.zip(values.drop(1)).fold(values.first()) { result, (operator, value) ->
            when (operator) {
                "+" -> result + value
                "-" -> result - value
                "*" -> result * value
                "/" -> if (value == 0) return null else result / value
                "%" -> if (value == 0) return null else result % value
                else -> return null
            }
        }.toString()
    }

    fun generic(type: String?): Pair<String, List<String>>? {
        val text = type?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val start = text.indexOf('<')
        val end = text.lastIndexOf('>')
        if (!text.first().isLetter() && text.first() !in "_\u0060") return null
        if (start < 0 || end <= start) return text to emptyList()
        return text.substring(0, start) to StructuralTypes.split(text.substring(start + 1, end), ',')
    }

    fun assignable(
        expected: String,
        actual: String,
        enumDeclaration: (String) -> MCFPPSymbol?,
        memberDeclaration: (String) -> MCFPPSymbol?,
        assign: (String, String) -> Boolean,
    ): Boolean? {
        if (expected.endsWith('?')) {
            return actual == "null" || assign(expected.dropLast(1).trimEnd(), actual.removeSuffix("?").trimEnd())
        }
        if (actual.endsWith('?') && values(actual).isNotEmpty() && expected != "any") return false
        val expectedUnion = union(expected)
        val actualUnion = union(actual)
        if (actualUnion.isNotEmpty()) return actualUnion.all { assign(expected, it) }
        if (expectedUnion.isNotEmpty()) return expectedUnion.any { assign(it, actual) }
        val expectedScalar = scalar(expected)
        val actualScalar = scalar(actual)
        if (expectedScalar != null) return expectedScalar == actualScalar
        if (expected == "double" && actualScalar?.primitive == "float") return false
        val expectedMember = enumMember(expected)?.let { memberDeclaration(expected) }
        val actualMember = enumMember(actual)?.let { memberDeclaration(actual) }
        if (expectedMember != null) {
            return actualMember != null && sameSymbol(expectedMember, actualMember)
        }
        if (expected == "nbt" && (actualScalar != null || actualMember != null)) return true
        if (actualMember != null) {
            val owner = enumMember(actualMember.typeName ?: actual)?.first ?: return null
            val expectedEnum = enumDeclaration(expected)
            if (expectedEnum != null) return enumDeclaration(owner)?.let { sameSymbol(expectedEnum, it) }
        }
        if (actualScalar != null || actualMember != null) return assign(expected, widen(actual))
        return null
    }
}
