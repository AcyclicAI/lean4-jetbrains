package plugin.lean.lsp

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspClientManagerListener
import com.intellij.platform.lsp.api.LspServerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.SemanticTokensParams
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.jsonrpc.Endpoint
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import plugin.lean.toolchain.ResolvedLeanToolchain
import plugin.lean.toolchain.execute
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

/** Older Lean versions can silently ignore unknown didOpen fields and build imports by default.
 * Check the selected installation's actual protocol type once per process, off the EDT. */
private fun supportsNoBuild(toolchain: ResolvedLeanToolchain, root: Path): Boolean = try {
    val probe = Files.createTempFile("lean-library-mode-", ".lean")
    try {
        Files.writeString(probe, """
            import Lean.Data.Lsp.Extra
            example (p : Lean.Lsp.LeanDidOpenTextDocumentParams) : Lean.Lsp.LeanDidOpenTextDocumentParams :=
              { p with dependencyBuildMode? := some .never }
        """.trimIndent())
        toolchain.command(root, listOf("lean", probe.toString())).execute(15_000)
        true
    } finally {
        Files.deleteIfExists(probe)
    }
} catch (error: IOException) {
    logger<LeanLibraryDocuments>().debug("Cannot confirm Lean library no-build support", error)
    false
}

/** The native client never synchronizes library sources. Only this tracker owns their open lifetimes. */
@Service(Service.Level.PROJECT)
internal class LeanLibraryDocuments(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private val manager = LspClientManager.getInstance(project)
    private val hub = project.service<LeanServerHub>()
    private val updates = Channel<Unit>(Channel.CONFLATED)
    private val supported = mutableMapOf<String, Boolean>()
    private class Entry(val sync: LibraryDocumentSync, val highlights: LibrarySemanticHighlights)
    private val documents = mutableMapOf<VirtualFile, Entry>()

    init {
        manager.addListener(object : LspClientManagerListener {
            override fun serverStateChanged(lspClient: LspClient) {
                if (lspClient.descriptor is LeanLspClientDescriptor) update()
            }
        }, this, true)
        scope.launch(Dispatchers.EDT) {
            try {
                for (ignored in updates) reconcile()
            } finally {
                withContext(NonCancellable + Dispatchers.EDT) {
                    documents.values.forEach { Disposer.dispose(it.sync) }
                    documents.clear()
                }
            }
        }
    }

    fun update() {
        updates.trySend(Unit)
    }

    fun refresh(serverId: String) {
        scope.launch(Dispatchers.EDT) {
            documents.values.forEach { if (it.sync.serverId == serverId) it.highlights.refresh() }
        }
    }

    private fun reconcile() {
        val clients = manager.getClients(LeanLspIntegrationProvider::class.java)
            .filter { it.state == LspServerState.Running }.associateBy { it.descriptor.roots.single().toNioPath() }
        supported.keys.retainAll(clients.values.map { (it.descriptor as LeanLspClientDescriptor).connectionId }.toSet())
        val owners = project.service<LeanLspProjectService>().libraryOwners
        val editors = FileEditorManager.getInstance(project)
        val index = ProjectFileIndex.getInstance(project)
        val active = mutableSetOf<VirtualFile>()
        for ((file, owner) in owners) {
            if (!file.isValid || !editors.isFileOpenWithRemotes(file) ||
                index.isInContent(file) || !index.isInLibrarySource(file)) continue
            val client = clients[owner] ?: continue
            val descriptor = client.descriptor as LeanLspClientDescriptor
            val id = descriptor.connectionId ?: continue
            val toolchain = descriptor.serverToolchain ?: continue
            val provider = client.initializeResult?.capabilities?.semanticTokensProvider ?: continue
            if (provider.full?.left != true && provider.full?.isRight != true) continue
            val legend = provider.legend ?: continue
            if (supported.putIfAbsent(id, false) == null) {
                scope.launch(Dispatchers.EDT) {
                    val available = runInterruptible(Dispatchers.IO) { supportsNoBuild(toolchain, owner) }
                    if (supported.replace(id, available) != null) update()
                }
            }
            if (supported[id] != true || hub.currentClient(id) !== client) continue
            val document = FileDocumentManager.getInstance().getCachedDocument(file) ?: continue
            val uri = descriptor.getFileUri(file)
            active.add(file)
            val current = documents[file]?.sync
            if (current?.serverId == id && current.uri == uri && current.document === document) continue
            current?.let(Disposer::dispose)
            val sync = LibraryDocumentSync(id, uri, document, client::getDocumentVersion) { method, params ->
                try {
                    hub.enqueue(id) { server ->
                        (server as Endpoint).notify(method, params)
                        CompletableFuture.completedFuture(Unit)
                    }
                } catch (_: ResponseErrorException) {
                    // The server stopped before dispatch. Its replacement will receive a fresh didOpen.
                    update()
                }
            }
            val params = SemanticTokensParams(TextDocumentIdentifier(uri))
            val highlights = LibrarySemanticHighlights(project, scope, document, legend, isCurrent = {
                file.isValid && editors.isFileOpenWithRemotes(file) && hub.currentClient(id) === client &&
                    project.service<LeanLspProjectService>().libraryOwners[file] == owner &&
                    descriptor.getFileUri(file) == uri && !index.isInContent(file)
            }) {
                hub.enqueue(id, { it.textDocumentService.semanticTokensFull(params) }, { it?.data.orEmpty() })
            }
            Disposer.register(sync, highlights)
            documents[file] = Entry(sync, highlights)
        }
        for (file in documents.keys - active) Disposer.dispose(documents.remove(file)!!.sync)
    }

    override fun dispose() {
        updates.close()
    }
}

/** Queue whole-document snapshots in edit order on the same dispatcher as native document requests. */
internal class LibraryDocumentSync(
    val serverId: String,
    val uri: String,
    val document: Document,
    private val version: (Document) -> Int,
    private val send: (String, Any) -> Unit
) : Disposable, DocumentListener {
    init {
        val item = TextDocumentItem(uri, "lean4", version(document), document.text)
        val params = LeanServerHub.gson.toJsonTree(DidOpenTextDocumentParams(item)).asJsonObject
        params.addProperty("dependencyBuildMode", "never")
        send("textDocument/didOpen", params)
        document.addDocumentListener(this, this)
    }

    override fun documentChanged(event: DocumentEvent) {
        val item = VersionedTextDocumentIdentifier(uri, version(document))
        val changes = listOf(TextDocumentContentChangeEvent(document.text))
        send("textDocument/didChange", DidChangeTextDocumentParams(item, changes))
    }

    override fun dispose() {
        send("textDocument/didClose", DidCloseTextDocumentParams(TextDocumentIdentifier(uri)))
    }
}
