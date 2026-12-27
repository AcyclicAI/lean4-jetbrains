package plugin.lean

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspClientManagerListener
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.fixtures.impl.CodeInsightTestFixtureImpl
import plugin.lean.language.LeanColor
import plugin.lean.rpc.LeanConfiguration
import plugin.lean.settings.LeanSettings
import plugin.lean.toolchain.LeanToolchainService
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/** Opt in with an installed elan toolchain. The fixture needs no network or existing Lake project. */
class LeanLibraryHighlightingTest : BasePlatformTestCase() {
    private val nativeLibraries get() = ApplicationInfo.getInstance().build.baselineVersion >= 263

    fun testDependencyFirst() = exercise(projectFirst = false)
    fun testDependencyWithRunningServer() = exercise(projectFirst = true)
    fun testDependencyWhileDiscoveryIsPending() = exercise(projectFirst = true, delayed = true)

    private fun exercise(projectFirst: Boolean, delayed: Boolean = false) {
        val toolchain = System.getenv("LEAN_LIBRARY_TEST_TOOLCHAIN") ?: return
        if (SystemInfo.isWindows) return
        // Asynchronous server refreshes can reschedule inlays and folding during a daemon pass.
        (myFixture as CodeInsightTestFixtureImpl).canChangeDocumentDuringHighlighting(true)
        val directory = Files.createTempDirectory("lean library test ")
        val workspace = directory.resolve("project")
        val settings = project.service<LeanSettings>()
        val editors = FileEditorManager.getInstance(project)
        val service = project.service<LeanToolchainService>()
        val index = ProjectFileIndex.getInstance(project)
        val nativeOpens = CopyOnWriteArrayList<Pair<LspClient, VirtualFile>>()
        LspClientManager.getInstance(project).addListener(object : LspClientManagerListener {
            override fun fileOpened(lspClient: LspClient, file: VirtualFile) {
                if (lspClient.descriptor.presentableName == "Lean 4") nativeOpens.add(lspClient to file)
            }
        }, testRootDisposable)
        fun write(name: String, text: String): VirtualFile {
            val path = workspace.resolve(name)
            Files.createDirectories(path.parent)
            Files.writeString(path, text)
            return checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
        }
        val pkg = ".lake/packages/mathlib"
        val source = "def libraryValue (x : Nat) := x + 1\n"
        val file = write("$pkg/Mathlib/Example.lean", source)
        write("$pkg/lakefile.toml", "name = \"mathlib\"\n[[lean_lib]]\nname = \"Mathlib\"")
        write("$pkg/lean-toolchain", toolchain)
        val artifact = write("$pkg/.lake/build/Generated.lean", source)
        val unrelated = write(".lake/unregistered/Unknown.lean", source)
        val main = write("Main.lean", source)
        write("lean-toolchain", toolchain)
        val root = write("lakefile.toml", """
            name = "example"
            [[require]]
            name = "mathlib"
            path = "$pkg"
        """.trimIndent()).parent
        // Record the actual wire messages, including the response to each semantic token request.
        val elan = Files.writeString(directory.resolve("elan"), """
            #!/bin/sh
            if [ "$4 $5" = "lake env" ]; then
                while [ -f ../pause ]; do sleep 0.1; done
            fi
            if [ "$4 $5" = "lake serve" ]; then
                tee "../requests-$$" | elan "$@" | tee "../responses-$$"
            else
                exec elan "$@"
            fi
        """.trimIndent())
        check(elan.toFile().setExecutable(true))
        val pause = directory.resolve("pause")
        if (delayed) Files.createFile(pause)
        settings.update(LeanConfiguration(
            toolchain = toolchain, elanExecutable = elan.toString(), enhancedSemanticHighlighting = false
        ))
        ModuleRootModificationUtil.addContentRoot(module, root)
        try {
            service.restart()
            if (projectFirst) {
                editors.openFile(main, true)
                await("Native project didOpen") { nativeOpens.any { it.second == main } }
                if (!delayed) await("Library discovery") { index.isInLibrarySource(file) }
            }
            myFixture.configureFromExistingVirtualFile(file)
            if (delayed) {
                assertFalse(index.isInLibrarySource(file))
                myFixture.doHighlighting()
                Files.delete(pause)
            }
            await("Library source") { index.isInLibrarySource(file) }
            assertFalse(index.isInContent(file))
            assertFalse(index.isExcluded(file))
            assertTrue(index.isExcluded(artifact))
            await("Standard semantic highlighting") { highlighted(false) }
            checkTrace(directory, 1, delayed)
            val document = myFixture.editor.document
            WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "-- 🐑\n") }
            await("Colors after editing") { highlighted(false) }
            settings.update(settings.configuration.copy(enhancedSemanticHighlighting = true))
            service.restart()
            await("Enhanced semantic highlighting after restart") { highlighted(true) }
            checkTrace(directory, 2, delayed)
            assertEquals(if (nativeLibraries) 2 else 0,
                nativeOpens.count { it.second == file })
            for ((client, _) in nativeOpens) {
                assertEquals(root, client.descriptor.roots.single())
                assertTrue(client.descriptor.isSupportedFile(file))
                assertFalse(client.descriptor.isSupportedFile(artifact))
                assertFalse(client.descriptor.isSupportedFile(unrelated))
            }
        } finally {
            editors.openFiles.forEach(editors::closeFile)
            settings.update(LeanConfiguration(enabled = false))
            service.restart()
            ModuleRootModificationUtil.updateModel(module) { model ->
                model.contentEntries.filter { it.file == root }.forEach(model::removeContentEntry)
            }
            FileUtil.delete(directory.toFile())
        }
    }

    private fun await(message: String, ready: () -> Boolean) =
        PlatformTestUtil.waitWithEventsDispatching(message, ready, 60)

    private fun highlighted(enhanced: Boolean): Boolean {
        if (nativeLibraries) myFixture.doHighlighting()
        val document = myFixture.editor.document
        val ranges = DocumentMarkupModel.forDocument(document, project, true).allHighlighters
        return ranges.any {
            val text = document.getText(it.textRange)
            if (enhanced) text == "libraryValue" && it.textAttributesKey == LeanColor.FUNCTION.key
            else text == "x" && it.textAttributesKey == LeanColor.VARIABLE.key
        }
    }

    private fun checkTrace(directory: Path, count: Int, delayed: Boolean) {
        val logs = Files.list(directory).use { paths ->
            paths.filter { it.fileName.toString().startsWith("requests-") }.toList()
        }
        val extra = if (delayed && nativeLibraries) 1 else 0
        assertEquals(count + extra, logs.size)
        val openedTexts = mutableListOf<String>()
        for (log in logs) {
            val messages = messages(log).filter {
                it["params"]?.asJsonObject?.getAsJsonObject("textDocument")?.get("uri")?.asString
                    ?.endsWith("/Mathlib/Example.lean") == true
            }
            if (messages.isEmpty()) continue
            val open = messages.single { it["method"].asString == "textDocument/didOpen" }
            openedTexts.add(open.getAsJsonObject("params").getAsJsonObject("textDocument")["text"].asString)
            val ids = messages.filter { it["method"].asString.startsWith("textDocument/semanticTokens/") }
                .map { it["id"] }
            val responses = directory.resolve(log.fileName.toString().replace("requests-", "responses-"))
            assertTrue("No semantic token response in $responses", messages(responses).any {
                it["id"] in ids && it["result"]?.isJsonObject == true &&
                    (it.getAsJsonObject("result").getAsJsonArray("data")?.size() ?: 0) > 0
            })
        }
        assertEquals(count, openedTexts.size)
        assertEquals(count - 1, openedTexts.count { it.startsWith("-- 🐑") })
    }

    private fun messages(log: Path): List<JsonObject> = Files.readString(log).split("Content-Length: ").drop(1)
        .mapNotNull { frame ->
            val body = frame.substringAfter("\r\n\r\n", "")
            if (!body.endsWith("}")) null else JsonParser.parseString(body).asJsonObject
        }
}
