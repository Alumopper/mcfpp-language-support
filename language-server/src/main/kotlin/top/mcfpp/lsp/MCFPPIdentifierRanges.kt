package top.mcfpp.lsp

import top.mcfpp.syntax.IdentifierSyntax

internal fun sourceIdentifier(spelling: String): String? =
    if (spelling.isNotEmpty() && (spelling.first() == '_' || spelling.first().isLetter()) &&
        spelling.all { it == '_' || it.isLetterOrDigit() } || spelling.length > 2 && spelling.first() == '`' &&
        spelling.last() == '`' && spelling.indexOf('`', 1) == spelling.lastIndex) IdentifierSyntax.canonicalName(spelling)
    else null

internal fun String.sourceIdentifierStart(end: Int): Int? {
    val last = getOrNull(end - 1) ?: return null
    if (last == '`') return lastIndexOf('`', end - 2).takeIf { it >= 0 }
    var start = end
    while (start > 0 && (this[start - 1] == '_' || this[start - 1].isLetterOrDigit())) start--
    return start.takeIf { it < end }
}

internal fun escapedIdentifierRange(line: String, index: Int): IntRange? {
    if ('`' !in line) return null
    var cursor = 0
    while (cursor < line.length && cursor <= index) {
        when (val current = line[cursor]) {
            '`' -> {
                val end = line.indexOf('`', cursor + 1).takeIf { it >= 0 }?.plus(1) ?: line.length
                if (index <= end) return cursor until end
                cursor = end
            }
            '"', '\'' -> {
                cursor++
                while (cursor < line.length) {
                    val value = line[cursor++]
                    if (value == current) break
                    if (value == '\\') cursor++
                }
            }
            '/' -> {
                if (line.getOrNull(cursor + 1) == '/') return null
                cursor++
            }
            else -> cursor++
        }
    }
    return null
}
