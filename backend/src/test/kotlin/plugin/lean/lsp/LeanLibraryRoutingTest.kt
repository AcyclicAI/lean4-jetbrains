package plugin.lean.lsp

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import plugin.lean.project.LeanSourceLibrary
import java.nio.file.Path

class LeanLibraryRoutingTest : BasePlatformTestCase() {
    private val a = Path.of("A")
    private val b = Path.of("B")

    fun testFirstOpenUsesDiscoveredOwnerForEveryKindOfSource() {
        for (path in listOf(".lake/packages/mathlib/Mathlib", "local", "toolchain/src/lean/Init")) {
            val file = myFixture.addFileToProject("$path/Example.lean", "").virtualFile
            val owner = LeanSourceLibrary(b, listOf(file.parent))
            assertNull(libraryOwner(file, emptyList(), null, emptySet()))
            assertEquals(b, libraryOwner(file, listOf(owner), null, emptySet()))
            val artifact = myFixture.addFileToProject("$path-other/Generated.lean", "").virtualFile
            assertNull(libraryOwner(artifact, listOf(owner), null, setOf(b)))
        }
    }

    fun testNestedCacheRequiresItsOwnRegisteredSourceRoot() {
        val root = myFixture.addFileToProject("Local/Source.lean", "").virtualFile.parent
        val file = myFixture.addFileToProject("Local/.lake/packages/Other/Module.lean", "").virtualFile
        val outer = LeanSourceLibrary(a, listOf(root))
        val inner = LeanSourceLibrary(b, listOf(file.parent))
        assertNull(libraryOwner(file, listOf(outer), null, setOf(a)))
        assertEquals(b, libraryOwner(file, listOf(outer, inner), null, setOf(a)))
    }

    fun testSharedFileKeepsItsRunningOwnerUntilCloseOrRemoval() {
        val file = myFixture.addFileToProject("Init/Prelude.lean", "").virtualFile
        val libraries = listOf(b, a).map { LeanSourceLibrary(it, listOf(file.parent)) }
        assertEquals(b, libraryOwner(file, libraries, null, setOf(b)))
        assertEquals(b, libraryOwner(file, libraries, b, setOf(a)))
        assertEquals(a, libraryOwner(file, libraries.drop(1), b, setOf(a, b)))
        assertEquals(a, libraryOwner(file, libraries, null, setOf(a, b)))
        assertEquals(a, libraryOwner(file, libraries.reversed(), null, emptySet()))
    }
}
