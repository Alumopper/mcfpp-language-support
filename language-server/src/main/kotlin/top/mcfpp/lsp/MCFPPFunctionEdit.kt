package top.mcfpp.lsp

import org.eclipse.lsp4j.Position

/** Rebinds an edited function body while its enclosing declaration and imports are still valid. */
internal data class MCFPPFunctionEdit(val start: Int, val end: Int) {
    fun analyze(
        previous: MCFPPDocumentAnalysis, current: String, checkCurrent: () -> Unit,
    ): MCFPPDocumentAnalysis? {
        // Keep original UTF-16 positions so all normal completion queries can use the fragment.
        val fragmentSource = buildString(end) {
            for (index in 0 until start) append(if (current[index] == '\n') '\n' else ' ')
            append(current, start, end)
        }
        val fragment = MCFPPDocumentIndex.analyze(previous.uri, fragmentSource, previous.targetVersion, checkCurrent)
        val declaration = fragment.compilationUnit?.typeDeclaration()?.singleOrNull()?.declarations()
            ?.functionDeclaration() ?: return null
        val close = declaration.curlBlock()?.RCURL()?.symbol ?: return null
        if (close.stopIndex < 0 || fragmentSource.offsetByCodePoints(0, close.stopIndex + 1) != end) return null
        val symbols = previous.topLevelSymbols + fragment.symbols.filterNot { it.topLevel }
        return fragment.copy(
            text = current,
            analysisText = current,
            namespaceName = previous.namespaceName,
            imports = previous.imports,
            symbols = symbols,
            typeMembers = previous.typeMembers,
            topLevelSymbols = previous.topLevelSymbols,
            declarationsByName = symbols.groupBy { it.name },
            isCompletionFragment = true,
            completionHeader = previous.compilationUnit,
        )
    }

    companion object {
        fun find(previous: MCFPPDocumentAnalysis, current: String, caret: Position): MCFPPFunctionEdit? {
            val old = previous.text
            if (previous.versionDirectives.isNotEmpty() || old == current) return null
            val first = old.commonPrefixWith(current).length
            var oldEnd = old.length
            var newEnd = current.length
            while (oldEnd > first && newEnd > first && old[oldEnd - 1] == current[newEnd - 1]) {
                oldEnd--
                newEnd--
            }
            val declarations = previous.compilationUnit?.typeDeclaration() ?: return null
            val matching = declarations.firstNotNullOfOrNull { wrapper ->
                val function = wrapper.declarations()?.functionDeclaration() ?: return@firstNotNullOfOrNull null
                val body = function.curlBlock() ?: return@firstNotNullOfOrNull null
                val open = body.LCURL()?.symbol?.stopIndex?.takeIf { it >= 0 } ?: return@firstNotNullOfOrNull null
                val close = body.RCURL()?.symbol?.startIndex?.takeIf { it > open } ?: return@firstNotNullOfOrNull null
                val from = old.offsetByCodePoints(0, open + 1)
                val to = old.offsetByCodePoints(0, close)
                if (first < from || oldEnd > to) return@firstNotNullOfOrNull null
                val start = old.offsetByCodePoints(0, function.start.startIndex)
                if (old.take(start).any(Char::isSurrogate)) return@firstNotNullOfOrNull null
                MCFPPFunctionEdit(start, to + 1 + newEnd - oldEnd)
            } ?: return null
            val offset = MCFPPTextChanges.positionToOffset(current, caret)
            return matching.takeIf { offset in it.start until it.end }
        }
    }
}
