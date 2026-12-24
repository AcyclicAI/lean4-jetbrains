package plugin.lean.lsp

import com.google.gson.JsonObject
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class LibraryDocumentSyncTest : BasePlatformTestCase() {
    fun testProbeRequiresExplicitSupportAndCleansUpOnFailure() {
        assertTrue(probeNoBuild { "\"never\"\n" })
        assertFalse(probeNoBuild { "" })
        assertFalse(probeNoBuild { "\"always\"" })
        lateinit var script: Path
        assertFalse(probeNoBuild {
            script = it
            throw IOException("unknown Lean protocol field")
        })
        assertFalse(Files.exists(script))
    }

    fun testNoBuildOpenOrderedChangesAndReopenWithUnsavedText() {
        val document = EditorFactory.getInstance().createDocument("def x := 0")
        val uri = "file:///dep/Test.lean"
        val events = mutableListOf<Pair<String, JsonObject>>()
        var version = 0
        fun open(id: String) = LibraryDocumentSync(id, uri, document, { ++version }) { method, params ->
            events.add(method to LeanServerHub.gson.toJsonTree(params).asJsonObject)
        }
        fun edit(text: String) = WriteCommandAction.runWriteCommandAction(project) { document.setText(text) }
        val first = open("server1")
        edit("def x := 1")
        edit("def x := 2")
        Disposer.dispose(first)
        edit("def x := 3")
        Disposer.dispose(open("server2"))
        assertEquals(listOf("didOpen", "didChange", "didChange", "didClose", "didOpen", "didClose"),
            events.map { it.first.substringAfter('/') })
        for ((method, params) in events) {
            assertEquals(uri, params.getAsJsonObject("textDocument").get("uri").asString)
            if (method.endsWith("didOpen")) assertEquals("never", params.get("dependencyBuildMode").asString)
        }
        assertEquals("def x := 3", events[4].second.getAsJsonObject("textDocument").get("text").asString)
        assertEquals("def x := 2", events[2].second.getAsJsonArray("contentChanges")[0].asJsonObject.get("text").asString)
        assertEquals(listOf(1, 2, 3, 4), events.mapNotNull { it.second.getAsJsonObject("textDocument").get("version")?.asInt })
    }
}
