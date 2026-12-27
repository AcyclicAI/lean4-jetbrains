package plugin.lean.lsp

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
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
import plugin.lean.rpc.LeanInfoviewEvent
import java.util.concurrent.CompletableFuture

/** Only for IDEs whose native client rejects non-content files. The client still owns the process,
 * initialization, request queue and document versions. One document is shared by all editor sessions. */
@Service(Service.Level.PROJECT)
internal class LegacyLibraryDocuments(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private val hub = project.service<LeanServerHub>()
    private val updates = Channel<Unit>(Channel.CONFLATED)
    private class Entry(val sync: LibraryDocumentSync, val highlights: LibrarySemanticHighlights?)
    private val documents = mutableMapOf<VirtualFile, Entry>()

    init {
        check(!nativeLibrarySupport)
        Disposer.register(this, hub.listen { if (it is LeanInfoviewEvent.Server) update() })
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

    /** Preserve a real close even when the same file is reopened before the next update. */
    fun closed(file: VirtualFile) {
        documents.remove(file)?.let { Disposer.dispose(it.sync) }
    }

    fun refresh(serverId: String) {
        scope.launch(Dispatchers.EDT) {
            documents.values.forEach { if (it.sync.serverId == serverId) it.highlights?.refresh() }
        }
    }

    private fun reconcile() {
        val editors = FileEditorManager.getInstance(project)
        val index = ProjectFileIndex.getInstance(project)
        val active = mutableSetOf<VirtualFile>()
        for (file in editors.openFilesWithRemotes) {
            if (!file.isValid || file.extension != "lean" || index.isInContent(file) ||
                !index.isInLibrarySource(file)) continue
            val id = hub.serverFor(file)?.id ?: continue
            val client = hub.currentClient(id) ?: continue
            val document = FileDocumentManager.getInstance().getCachedDocument(file) ?: continue
            val uri = client.descriptor.getFileUri(file)
            active.add(file)
            val current = documents[file]?.sync
            if (current?.serverId == id && current.uri == uri && current.document === document) continue
            closed(file)
            val sync = LibraryDocumentSync(id, uri, document, client::getDocumentVersion) { method, params ->
                if (project.isDisposed) return@LibraryDocumentSync
                try {
                    hub.enqueue(id) { server ->
                        (server as Endpoint).notify(method, params)
                        CompletableFuture.completedFuture(Unit)
                    }
                } catch (_: ResponseErrorException) {
                    // The replacement process receives a fresh didOpen when it initializes.
                    update()
                }
            }
            // Keep synchronization available to the InfoView even without a full-token provider.
            val provider = client.initializeResult?.capabilities?.semanticTokensProvider
            if (provider == null || (provider.full?.left != true && provider.full?.isRight != true)) {
                documents[file] = Entry(sync, null)
                continue
            }
            val params = SemanticTokensParams(TextDocumentIdentifier(uri))
            val highlights = LibrarySemanticHighlights(project, scope, document, provider.legend, isCurrent = {
                file.isValid && editors.isFileOpenWithRemotes(file) && !index.isInContent(file) &&
                    hub.currentClient(id) === client && client.descriptor.isSupportedFile(file) &&
                    client.descriptor.getFileUri(file) == uri
            }) {
                hub.enqueue(id, { it.textDocumentService.semanticTokensFull(params) }, { it?.data.orEmpty() })
            }
            Disposer.register(sync, highlights)
            documents[file] = Entry(sync, highlights)
        }
        for (file in documents.keys - active) closed(file)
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
