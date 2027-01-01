package io.github.hchasezhang.humanreviewmarker.editor

import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class IntelliJWorkspaceResolverPlatformTest : BasePlatformTestCase() {

    private lateinit var rootDirectory: Path

    override fun setUp() {
        super.setUp()
        rootDirectory = Files.createTempDirectory("hrm-resolver-test")
        val rootVirtualFile = refreshLocalPath(rootDirectory)
        val module = ModuleManager.getInstance(project).modules.first()
        ModuleRootModificationUtil.addContentRoot(module, rootVirtualFile)
    }

    override fun tearDown() {
        try {
            deleteRecursively(rootDirectory)
        } finally {
            super.tearDown()
        }
    }

    fun testResolvesProjectFileAgainstDirectoryContentRoot() {
        val sourceDirectory = Files.createDirectories(rootDirectory.resolve("src"))
        Files.writeString(sourceDirectory.resolve("app.ts"), "alpha\nbeta\n", StandardCharsets.UTF_8)
        val file = refreshLocalPath(sourceDirectory.resolve("app.ts"))
        val resolver = IntelliJWorkspaceResolver(project)
        val resolved = resolver.resolve(file)

        assertNotNull(resolved)
        assertEquals("src/app.ts", resolved?.relativePath)
        assertTrue(resolver.contentRootDirectories().isNotEmpty())
        assertEquals(rootDirectory.toAbsolutePath().normalize(), resolved?.rootDirectory?.toAbsolutePath()?.normalize())
    }

    fun testSkipsDirectories() {
        val sourceDirectory = Files.createDirectories(rootDirectory.resolve("src"))
        val directory = refreshLocalPath(sourceDirectory)
        val resolver = IntelliJWorkspaceResolver(project)

        assertNull(resolver.resolve(directory))
    }

    fun testResolvesPathStringsForMissingFilesAndDirectories() {
        val sourceDirectory = Files.createDirectories(rootDirectory.resolve("src"))
        val resolver = IntelliJWorkspaceResolver(project)

        val missingFile = resolver.resolvePath(rootDirectory.resolve("src/missing.ts").toString())
        assertNotNull(missingFile)
        assertEquals("src/missing.ts", missingFile?.relativePath)
        val directory = resolver.resolvePath(sourceDirectory.toString())
        assertEquals("src", directory?.relativePath)
        assertNull(resolver.resolvePath(rootDirectory.parent.resolve("outside.ts").toString()))
    }

    private fun refreshLocalPath(path: Path): VirtualFile {
        return requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)) {
            "Cannot find VFS file for $path"
        }
    }

    private fun deleteRecursively(directory: Path) {
        if (!Files.exists(directory)) {
            return
        }
        Files.walk(directory).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }
}
