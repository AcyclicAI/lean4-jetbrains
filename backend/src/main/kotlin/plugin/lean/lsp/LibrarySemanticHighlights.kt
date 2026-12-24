package plugin.lean.lsp

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.eclipse.lsp4j.SemanticTokensLegend
import java.util.concurrent.CompletableFuture

internal data class LibraryToken(val start: Int, val end: Int, val key: TextAttributesKey)

/** LSP positions and IntelliJ offsets both count UTF-16 code units. Columns reset on a line delta. */
internal fun decodeLibraryTokens(
    document: Document,
    legend: SemanticTokensLegend,
    data: List<Int>
): List<LibraryToken> = buildList {
    if (data.size % 5 != 0) return@buildList
    val colors = LeanSemanticTokensSupport()
    var line = 0
    var column = 0
    for (i in data.indices step 5) {
        val delta = data[i]
        val start = data[i + 1]
        val length = data[i + 2]
        if (delta < 0 || start < 0 || delta >= document.lineCount - line) break
        line += delta
        if (delta != 0) column = 0
        val offset = document.getLineStartOffset(line)
        val width = document.getLineEndOffset(line) - offset
        if (start > width - column) break
        column += start
        if (length <= 0 || length > width - column) continue
        val type = legend.tokenTypes.getOrNull(data[i + 3]) ?: continue
        val bits = data[i + 4]
        val modifiers = if (bits == 0) emptyList() else legend.tokenModifiers.filterIndexed { bit, _ ->
            bit < Int.SIZE_BITS && bits and (1 shl bit) != 0
        }
        val key = colors.getTextAttributesKey(type, modifiers) ?: continue
        add(LibraryToken(offset + column, offset + column + length, key))
    }
}

/** One renderer per open URI and server lifetime. Lean can refresh a prefix while a request is in flight. */
internal class LibrarySemanticHighlights(
    project: Project,
    scope: CoroutineScope,
    private val document: Document,
    legend: SemanticTokensLegend,
    isCurrent: () -> Boolean,
    request: () -> CompletableFuture<List<Int>>
) : Disposable, DocumentListener {
    private val model = DocumentMarkupModel.forDocument(document, project, true)
    private val ranges = mutableListOf<RangeHighlighter>()
    private val refreshes = Channel<Unit>(Channel.CONFLATED)
    private val worker = scope.launch(Dispatchers.EDT) {
        for (ignored in refreshes) {
            if (!isCurrent()) continue
            val stamp = document.modificationStamp
            val data = try {
                request().await()
            } catch (error: CancellationException) {
                ensureActive()
                continue
            } catch (error: Exception) {
                logger<LibrarySemanticHighlights>().debug("Lean library token request ended", error)
                continue
            }
            val tokens = withContext(Dispatchers.Default) {
                readAction {
                    if (document.modificationStamp != stamp) null else decodeLibraryTokens(document, legend, data)
                }
            } ?: continue
            if (document.modificationStamp == stamp && isCurrent()) replace(tokens)
        }
    }

    init {
        document.addDocumentListener(this, this)
        refresh()
    }

    fun refresh() {
        refreshes.trySend(Unit)
    }

    override fun documentChanged(event: DocumentEvent) {
        replace(emptyList())
        refresh()
    }

    // A new processed prefix often extends an identical one. Keep its existing editor ranges.
    private fun replace(tokens: List<LibraryToken>) {
        var keep = 0
        while (keep < minOf(tokens.size, ranges.size)) {
            val range = ranges[keep]
            val token = tokens[keep]
            if (!range.isValid || range.startOffset != token.start || range.endOffset != token.end ||
                range.textAttributesKey != token.key) break
            keep++
        }
        while (ranges.size > keep) ranges.removeAt(ranges.lastIndex).dispose()
        for (i in keep until tokens.size) {
            val token = tokens[i]
            ranges.add(model.addRangeHighlighter(
                token.key, token.start, token.end, HighlighterLayer.ADDITIONAL_SYNTAX, HighlighterTargetArea.EXACT_RANGE
            ))
        }
    }

    override fun dispose() {
        worker.cancel()
        refreshes.close()
        replace(emptyList())
    }
}
