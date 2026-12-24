package plugin.lean

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.roots.AdditionalLibraryRootsProvider
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClient
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspClientManagerListener
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import plugin.lean.language.LeanColor
import plugin.lean.rpc.LeanConfiguration
import plugin.lean.settings.LeanSettings
import plugin.lean.toolchain.LeanToolchainService
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** Opt-in, using an installed elan toolchain and local dependencies only. */
class LeanLibraryHighlightingTest : BasePlatformTestCase() {
    fun testLibraryFirstWithRealLakeServer() {
        val toolchain = System.getenv("LEAN_LIBRARY_TEST_TOOLCHAIN") ?: return
        val directory = Files.createTempDirectory("lean library test ")
        val workspace = directory.resolve("project")
        val settings = project.service<LeanSettings>()
        val editors = FileEditorManager.getInstance(project)
        val service = project.service<LeanToolchainService>()
        val index = ProjectFileIndex.getInstance(project)
        val nativeOpens = ConcurrentHashMap.newKeySet<VirtualFile>()
        LspClientManager.getInstance(project).addListener(object : LspClientManagerListener {
            override fun fileOpened(lspClient: LspClient, file: VirtualFile) {
                if (lspClient.descriptor.presentableName == "Lean 4") nativeOpens.add(file)
            }
        }, testRootDisposable)
        val fs = LocalFileSystem.getInstance()
        fun write(path: Path, text: String): VirtualFile {
            Files.createDirectories(path.parent)
            Files.writeString(path, text)
            return checkNotNull(fs.refreshAndFindFileByNioFile(path))
        }
        val source = "def libraryValue (x : Nat) := x + 1\n"
        fun dependency(name: String, path: Path): VirtualFile {
            write(path.resolve("lakefile.toml"), "name = \"$name\"\n[[lean_lib]]\nname = \"$name\"")
            return write(path.resolve("$name/Example.lean"), source)
        }
        val pkg = dependency("Pkg", workspace.resolve(".lake/packages/Pkg"))
        val stale = workspace.resolve(".lake/packages/Pkg/Pkg/Stale.lean")
        write(stale, "def stale := 1")
        val missing = write(stale.resolveSibling("Missing.lean"), "import Pkg.Stale\n" + source)
        val main = write(workspace.resolve("Main.lean"), source)
        val local = dependency("Local", directory.resolve("Local"))
        write(workspace.resolve("lean-toolchain"), toolchain)
        write(workspace.resolve("lakefile.toml"), """
            name = "example"
            [[require]]
            name = "Pkg"
            path = ".lake/packages/Pkg"
            [[require]]
            name = "Local"
            path = "../Local"
        """.trimIndent())
        val root = checkNotNull(fs.refreshAndFindFileByNioFile(workspace))
        val semanticKeys = setOf(
            LeanColor.VARIABLE.key, LeanColor.PARAMETER.key, LeanColor.FUNCTION.key,
            LeanColor.TYPE.key, LeanColor.PROPERTY.key
        )
        fun highlighted(file: VirtualFile, key: LeanColor? = null): Boolean {
            val document = FileDocumentManager.getInstance().getCachedDocument(file) ?: return false
            return DocumentMarkupModel.forDocument(document, project, true).allHighlighters.any {
                if (key != null) it.textAttributesKey == key.key else it.textAttributesKey in semanticKeys
            }
        }
        fun checkSource(file: VirtualFile) {
            editors.openFile(file, true)
            PlatformTestUtil.waitWithEventsDispatching("Library discovery for ${file.path}", {
                index.isInLibrarySource(file)
            }, 30)
            assertFalse(index.isInContent(file))
            PlatformTestUtil.waitWithEventsDispatching("Semantic colors for ${file.path}", { highlighted(file) }, 45)
        }
        settings.update(LeanConfiguration(toolchain = toolchain, enhancedSemanticHighlighting = false))
        ModuleRootModificationUtil.addContentRoot(module, root)
        try {
            service.restart()
            checkSource(pkg)
            checkSource(local)
            val core = AdditionalLibraryRootsProvider.EP_NAME.extensionList
                .flatMap { it.getAdditionalProjectLibraries(project) }.flatMap { it.sourceRoots }
                .firstNotNullOf { it.findFileByRelativePath("Init/Data/Nat/Basic.lean") }
            checkSource(core)
            editors.closeFile(core)
            editors.openFile(missing, true)
            val document = checkNotNull(FileDocumentManager.getInstance().getDocument(pkg))
            WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "-- 🐑\n") }
            PlatformTestUtil.waitWithEventsDispatching("Colors after editing", { highlighted(pkg) }, 15)
            assertFalse(highlighted(missing))
            assertFalse(Files.exists(workspace.resolve(".lake/packages/Pkg/.lake/build/lib/lean/Pkg/Stale.olean")))
            editors.closeFile(pkg)
            PlatformTestUtil.waitWithEventsDispatching("Library colors cleared", { !highlighted(pkg) }, 10)
            checkSource(pkg)
            editors.openFile(main, true)
            assertTrue(index.isInContent(main))
            settings.update(settings.configuration.copy(enhancedSemanticHighlighting = true))
            service.restart()
            PlatformTestUtil.waitWithEventsDispatching("Enhanced colors after restart", {
                highlighted(pkg, LeanColor.FUNCTION)
            }, 90)
            PlatformTestUtil.waitWithEventsDispatching("Native project document", { main in nativeOpens }, 10)
            assertEquals(setOf(main), nativeOpens)
            assertFalse(index.isInContent(pkg))
            assertFalse(highlighted(missing))
            assertFalse(Files.exists(workspace.resolve(".lake/packages/Pkg/.lake/build/lib/lean/Pkg/Stale.olean")))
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
}
