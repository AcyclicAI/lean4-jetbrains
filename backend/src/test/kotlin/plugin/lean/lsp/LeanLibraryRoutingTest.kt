package plugin.lean.lsp

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import plugin.lean.project.LeanSourceLibrary
import plugin.lean.tooling.LeanWorkspace
import java.nio.file.Path

class LeanLibraryRoutingTest : BasePlatformTestCase() {
    private val a = LeanWorkspace(Path.of("A"), true)
    private val b = LeanWorkspace(Path.of("B"), true)

    fun testPackageNeedsADiscoveredSourceRootEvenWithItsOwnLakefile() {
        val path = ".lake/packages/mathlib"
        val root = myFixture.addFileToProject("$path/lakefile.lean", "").virtualFile.parent
        val file = myFixture.addFileToProject("$path/Mathlib/Example.lean", "").virtualFile
        val owner = LeanSourceLibrary(a, listOf(root))
        assertNull(libraryOwner(file, emptyList(), null, emptySet()))
        assertEquals(a, libraryOwner(file, listOf(owner), null, emptySet()))
        for (other in listOf("$path/.lake/build/Generated.lean", "$path-other/Source.lean", ".lake/build/Main.lean")) {
            val artifact = myFixture.addFileToProject(other, "").virtualFile
            assertNull(libraryOwner(artifact, listOf(owner), a, setOf(a.root())))
        }
    }

    fun testNestedCacheRequiresItsOwnRegisteredSourceRoot() {
        val outer = myFixture.addFileToProject("Local/Source.lean", "").virtualFile.parent
        val file = myFixture.addFileToProject("Local/.lake/packages/Other/Module.lean", "").virtualFile
        val libraries = listOf(LeanSourceLibrary(a, listOf(outer)), LeanSourceLibrary(b, listOf(file.parent)))
        assertEquals(b, libraryOwner(file, libraries, a, setOf(a.root())))
    }

    fun testSharedSourceKeepsItsRunningOwnerUntilCloseOrRemoval() {
        val file = myFixture.addFileToProject("Shared/Example.lean", "").virtualFile
        val libraries = listOf(b, a).map { LeanSourceLibrary(it, listOf(file.parent)) }
        assertEquals(b, libraryOwner(file, libraries, null, setOf(b.root())))
        assertEquals(b, libraryOwner(file, libraries, b, setOf(a.root())))
        assertEquals(a, libraryOwner(file, libraries.drop(1), b, setOf(b.root())))
        assertEquals(a, libraryOwner(file, libraries, null, emptySet()))
    }
}
