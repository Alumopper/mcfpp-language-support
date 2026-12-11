package top.mcfpp.lsp

import org.eclipse.lsp4j.Position
import top.mcfpp.language.McfppCodeMask

internal enum class MCFPPArgumentGroup {
    READ_ONLY,
    NORMAL
}

internal data class MCFPPCallContext(
    val name: String,
    val qualifier: String?,
    val qualifierSeparator: Char?,
    val argumentGroup: MCFPPArgumentGroup,
    val activeParameter: Int,
    val arguments: List<String>,
    val readOnlyArguments: List<String> = emptyList(),
    val argumentPositions: List<Position> = emptyList()
)

/** Finds incomplete call expressions without requiring the parser to recover a missing closing delimiter. */
internal object MCFPPCallContextFinder {
    private val nonCallKeywords = setOf(
        "func", "constructor", "if", "else", "while", "for", "do", "try", "store", "execute",
        "return", "data", "enum", "import", "namespace", "as", "from"
    )

    fun findCandidates(text: String, position: Position): List<MCFPPCallContext> {
        val cursorOffset = MCFPPTextChanges.positionToOffset(text, position)
        if (cursorOffset <= 0) {
            return emptyList()
        }
        val mask = McfppCodeMask.scan(text, cursorOffset)
        val expectedOpen = ArrayDeque<Char>()
        val candidates = mutableListOf<MCFPPCallContext>()
        var index = cursorOffset - 1

        while (index >= mask.start()) {
            if (!mask.includes(index)) {
                index -= 1
                continue
            }
            when (val character = text[index]) {
                ')' -> expectedOpen.addLast('(')
                ']' -> expectedOpen.addLast('[')
                '}' -> expectedOpen.addLast('{')
                '>' -> {
                    val angleOpen = matchingOpen(text, index, '<', '>', mask)
                    if (angleOpen >= 0 && parseHead(text, angleOpen, mask) != null) {
                        index = angleOpen - 1
                        continue
                    }
                }
                '(', '[', '{' -> {
                    if (expectedOpen.lastOrNull() == character) {
                        expectedOpen.removeLast()
                    } else if (expectedOpen.isEmpty()) {
                        if (character == '(') {
                            buildContext(text, index, cursorOffset, mask, MCFPPArgumentGroup.NORMAL)?.let(candidates::add)
                        } else if (character != '{') {
                            break
                        } else {
                            // A cursor inside a trailing lambda still belongs to its call.
                        }
                    }
                }
                '<' -> if (expectedOpen.isEmpty()) {
                    buildContext(text, index, cursorOffset, mask, MCFPPArgumentGroup.READ_ONLY)?.let(candidates::add)
                }
            }
            index -= 1
        }
        return candidates
    }

    private fun buildContext(
        text: String,
        openOffset: Int,
        cursorOffset: Int,
        mask: McfppCodeMask,
        group: MCFPPArgumentGroup
    ): MCFPPCallContext? {
        val head = parseHead(text, openOffset, mask) ?: return null
        val argumentRanges = splitArgumentRanges(text, openOffset + 1, cursorOffset, mask)
        val arguments = argumentRanges.map { text.substring(it.first, it.last + 1) }
        val readOnlyArguments = if (group == MCFPPArgumentGroup.NORMAL) {
            readOnlyArgumentsBefore(text, openOffset, mask)
        } else {
            arguments
        }
        return MCFPPCallContext(
            name = head.name,
            qualifier = head.qualifier,
            qualifierSeparator = head.separator,
            argumentGroup = group,
            activeParameter = (arguments.size - 1).coerceAtLeast(0),
            arguments = arguments,
            readOnlyArguments = readOnlyArguments,
            argumentPositions = argumentRanges.map { offsetToPosition(text, it.first) }
        )
    }

    private fun readOnlyArgumentsBefore(text: String, normalOpenOffset: Int, mask: McfppCodeMask): List<String> {
        val closeOffset = skipWhitespaceBackward(text, normalOpenOffset - 1)
        if (closeOffset < 0 || text[closeOffset] != '>') {
            return emptyList()
        }
        val openOffset = matchingOpen(text, closeOffset, '<', '>', mask)
        if (openOffset < 0 || parseHead(text, openOffset, mask) == null) {
            return emptyList()
        }
        return splitArgumentRanges(text, openOffset + 1, closeOffset, mask)
            .map { text.substring(it.first, it.last + 1) }
    }

    private data class CallHead(val name: String, val qualifier: String?, val separator: Char?)

    private fun parseHead(text: String, openOffset: Int, mask: McfppCodeMask): CallHead? {
        var headEnd = openOffset
        var index = skipWhitespaceBackward(text, headEnd - 1)
        if (openOffset < text.length && text[openOffset] == '(' && index >= 0 && text[index] == '>') {
            val genericOpen = matchingOpen(text, index, '<', '>', mask)
            if (genericOpen < 0) {
                return null
            }
            headEnd = genericOpen
            index = skipWhitespaceBackward(text, headEnd - 1)
        }
        val nameEnd = index + 1
        val start = text.sourceIdentifierStart(nameEnd) ?: return null
        val spelling = text.substring(start, nameEnd)
        val name = sourceIdentifier(spelling) ?: return null
        if (spelling in nonCallKeywords) {
            return null
        }

        val beforeName = skipWhitespaceBackward(text, start - 1)
        val separator = text.getOrNull(beforeName)?.takeIf { it == '.' || it == ':' }
        if (spelling == "new" && separator != '.') {
            return null
        }
        val qualifier = separator?.let {
            if (it == '.') return@let top.mcfpp.language.MemberExpressions.receiverBefore(text, beforeName)
            var qualifierEnd = skipWhitespaceBackward(text, beforeName - 1) + 1
            var qualifierStart = qualifierEnd - 1
            while (qualifierStart >= 0 && (isIdentifierPart(text[qualifierStart]) || text[qualifierStart] == '.')) {
                qualifierStart -= 1
            }
            text.substring(qualifierStart + 1, qualifierEnd).takeIf(String::isNotBlank)
        }

        val keywordEnd = if (separator == null) beforeName + 1 else -1
        if (keywordEnd > 0) {
            var keywordIndex = skipWhitespaceBackward(text, keywordEnd - 1)
            val previousWordEnd = keywordIndex + 1
            while (keywordIndex >= 0 && isIdentifierPart(text[keywordIndex])) {
                keywordIndex -= 1
            }
            if (previousWordEnd > keywordIndex + 1 && text.substring(keywordIndex + 1, previousWordEnd) in setOf("func", "data", "enum", "namespace", "import")) {
                return null
            }
        }
        return CallHead(name, qualifier, separator)
    }

    private fun splitArgumentRanges(text: String, start: Int, end: Int, mask: McfppCodeMask): List<IntRange> {
        if (start >= end) {
            return listOf(start until start)
        }
        val result = mutableListOf<IntRange>()
        var segmentStart = start
        var parentheses = 0
        var brackets = 0
        var braces = 0
        var angles = 0
        var index = start
        while (index < end) {
            if (!mask.includes(index)) {
                index += 1
                continue
            }
            when (text[index]) {
                '(' -> parentheses += 1
                ')' -> if (parentheses > 0) parentheses -= 1
                '[' -> brackets += 1
                ']' -> if (brackets > 0) brackets -= 1
                '{' -> braces += 1
                '}' -> if (braces > 0) braces -= 1
                '<' -> if (matchingClose(text, index, end, mask) >= 0 && parseHead(text, index, mask) != null) angles += 1
                '>' -> if (angles > 0) angles -= 1
                ',' -> if (parentheses == 0 && brackets == 0 && braces == 0 && angles == 0) {
                    result += segmentStart until index
                    segmentStart = index + 1
                }
            }
            index += 1
        }
        result += segmentStart until end
        return result
    }

    private fun matchingOpen(text: String, closeOffset: Int, open: Char, close: Char, mask: McfppCodeMask): Int {
        var depth = 1
        var index = closeOffset - 1
        while (index >= mask.start()) {
            if (mask.includes(index)) {
                when (text[index]) {
                    close -> depth += 1
                    open -> {
                        depth -= 1
                        if (depth == 0) return index
                    }
                }
            }
            index -= 1
        }
        return -1
    }

    private fun matchingClose(text: String, openOffset: Int, end: Int, mask: McfppCodeMask): Int {
        var depth = 1
        var index = openOffset + 1
        while (index < end) {
            if (mask.includes(index)) {
                when (text[index]) {
                    '<' -> depth += 1
                    '>' -> {
                        depth -= 1
                        if (depth == 0) return index
                    }
                }
            }
            index += 1
        }
        return -1
    }

    private fun skipWhitespaceBackward(text: String, start: Int): Int {
        var index = start
        while (index >= 0 && text[index].isWhitespace()) index -= 1
        return index
    }

    private fun isIdentifierPart(character: Char): Boolean = character == '_' || character.isLetterOrDigit()

}
