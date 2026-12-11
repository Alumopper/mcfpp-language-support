package top.mcfpp.lsp

import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import top.mcfpp.syntax.SourcePositions

internal fun SourcePositions.utf16Position(offset: Int): Position =
    point(offset).let { Position(it.line(), it.column()) }

internal fun SourcePositions.codePointPosition(codePoint: Int): Position = utf16Position(offset(codePoint))

internal fun SourcePositions.range(span: SourcePositions.Span): Range =
    Range(utf16Position(span.start()), utf16Position(span.end()))
