package plugin.lean.lsp

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.eclipse.lsp4j.SemanticTokensLegend
import plugin.lean.language.LeanColor
import java.util.concurrent.CompletableFuture

class LibrarySemanticHighlightsTest : BasePlatformTestCase() {
    private val legend = SemanticTokensLegend(listOf("type", "property", "leanSorryLike"), listOf("unused", "static"))

    fun testRelativeUtf16PositionsAndServerSpecificLegend() {
        val document = EditorFactory.getInstance().createDocument("🐑 α abc\nsorry")
        val data = listOf(0, 3, 1, 0, 0, 0, 2, 3, 1, 2, 1, 0, 5, 2, 0)
        assertEquals(listOf(
            LibraryToken(3, 4, LeanColor.TYPE.key),
            LibraryToken(5, 8, LeanColor.STATIC_PROPERTY.key),
            LibraryToken(9, 14, LeanColor.SORRY_LIKE.key)
        ), decodeLibraryTokens(document, legend, data))
        assertEmpty(decodeLibraryTokens(document, legend, data.dropLast(1)))
        assertEmpty(decodeLibraryTokens(document, legend, listOf(0, 2, Int.MAX_VALUE, 0, 0, 0, 1, 1, 99, 0)))
    }

    fun testPartialResultsRefreshAndStaleResponsesCannotRepaint() {
        val scope = CoroutineScope(Dispatchers.Default)
        val document = EditorFactory.getInstance().createDocument("A b")
        val model = DocumentMarkupModel.forDocument(document, project, true)
        val unrelated = model.addRangeHighlighter(LeanColor.KEYWORD.key, 0, 1, 1, HighlighterTargetArea.EXACT_RANGE)
        val replies = mutableListOf<CompletableFuture<List<Int>>>()
        var current = true
        val renderer = LibrarySemanticHighlights(project, scope, document, legend, { current }) {
            CompletableFuture<List<Int>>().also(replies::add)
        }
        fun waitFor(condition: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching("Token update", condition, 5)
        val first = listOf(0, 0, 1, 0, 0)
        val both = first + listOf(0, 2, 1, 1, 0)
        try {
            waitFor { replies.size == 1 }
            repeat(4) { renderer.refresh() }
            replies[0].complete(first)
            waitFor { replies.size == 2 && model.allHighlighters.size == 2 }
            replies[1].complete(both)
            waitFor { model.allHighlighters.size == 3 }
            renderer.refresh()
            waitFor { replies.size == 3 }
            WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "C") }
            replies[2].complete(both)
            waitFor { replies.size == 4 }
            assertEquals(listOf(unrelated), model.allHighlighters.toList())
            current = false
            replies[3].complete(first)
            renderer.refresh()
        } finally {
            Disposer.dispose(renderer)
            scope.cancel()
        }
        assertEquals(listOf(unrelated), model.allHighlighters.toList())
        unrelated.dispose()
    }
}
