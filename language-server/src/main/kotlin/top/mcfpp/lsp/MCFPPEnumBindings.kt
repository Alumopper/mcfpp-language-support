package top.mcfpp.lsp

import top.mcfpp.backend.NbtEncoding
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.primitive.StringTag

private val numericEnumBinding = Regex("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?[bBsSlLfFdD]?")

internal fun literalEnumBinding(name: String, expression: String?): Tag<*>? {
    if (expression == null) return StringTag(name)
    if (expression.firstOrNull() !in listOf('{', '[', '"', '\'') &&
        expression != "true" && expression != "false" && !numericEnumBinding.matches(expression)) return null
    return try {
        NbtEncoding.parse(expression)
    } catch (_: Exception) {
        null
    }
}
