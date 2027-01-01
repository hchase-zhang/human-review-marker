package io.github.hchasezhang.humanreviewmarker

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class PathsTest {

    @Test
    fun `resolves a Unix file to its content root and POSIX relative path`() {
        val location = resolveWorkspaceFileLocation("/repo/src/app.ts", listOf("/repo"))

        assertEquals(WorkspaceFileLocation("/repo", "src/app.ts"), location)
    }

    @Test
    fun `converts Windows absolute paths to POSIX relative paths`() {
        val location = resolveWorkspaceFileLocation("D:\\Repo\\Src\\App.ts", listOf("D:/Repo"))

        assertEquals(WorkspaceFileLocation("D:/Repo", "Src/App.ts"), location)
    }

    @Test
    fun `assigns a file in nested content roots to the outermost root`() {
        val location = resolveWorkspaceFileLocation(
            "D:/Repo/Src/App.ts",
            listOf("D:/Repo/Src", "D:/Repo", "D:/Repo/Src/Module"),
        )

        assertEquals(WorkspaceFileLocation("D:/Repo", "Src/App.ts"), location)
    }

    @Test
    fun `matches content roots only at directory boundaries`() {
        assertNull(resolveWorkspaceFileLocation("/repo2/a.ts", listOf("/repo")))
        assertNull(resolveWorkspaceFileLocation("/other/a.ts", listOf("/repo", "/repo2")))
        assertNull(resolveWorkspaceFileLocation("/repo", listOf("/repo")))
    }

    @Test
    fun `normalizes separators, trailing slashes, and repeated slashes`() {
        assertEquals("/repo/src/a.ts", normalizeAbsolutePathForMatching("/repo//src\\a.ts"))
        assertEquals("D:/Repo", normalizeAbsolutePathForMatching("D:\\Repo\\"))
        assertEquals(
            WorkspaceFileLocation("D:/Repo", "a/b.ts"),
            resolveWorkspaceFileLocation("D:/Repo/a//b.ts", listOf("D:\\Repo\\")),
        )
    }

    @Test
    fun `resolves files under a filesystem root content root`() {
        assertEquals(
            WorkspaceFileLocation("/", "repo/src/a.ts"),
            resolveWorkspaceFileLocation("/repo/src/a.ts", listOf("/")),
        )
    }

    @Test
    fun `normalizes dot and inner dot dot segments before computing relative keys`() {
        assertEquals(
            WorkspaceFileLocation("/repo", "src/a.ts"),
            resolveWorkspaceFileLocation("/repo/./src/../src/a.ts", listOf("/repo")),
        )
        assertEquals(
            WorkspaceFileLocation("/repo", "a.ts"),
            resolveWorkspaceFileLocation("/repo/sub/../a.ts", listOf("/repo")),
        )
    }

    @Test
    fun `rejects paths escaping the root through dot dot segments`() {
        assertNull(resolveWorkspaceFileLocation("/repo/sub/../../outside.ts", listOf("/repo")))
        assertNull(resolveWorkspaceFileLocation("/repo/../outside.ts", listOf("/repo")))
        assertNull(resolveWorkspaceFileLocation("/repo", listOf("/repo")))
    }

    @Test
    fun `matches Windows drive roots ignoring case while preserving relative path casing`() {
        assertEquals(
            WorkspaceFileLocation("d:/repo", "Src/A.ts"),
            resolveWorkspaceFileLocation("D:\\Repo\\Src\\A.ts", listOf("d:\\repo\\")),
        )
        assertEquals(
            WorkspaceFileLocation("D:/Repo", "Src/A.ts"),
            resolveWorkspaceFileLocation("d:/repo/src/../Src/A.ts", listOf("D:/Repo")),
        )
        assertNull(resolveWorkspaceFileLocation("D:/repo2/a.ts", listOf("d:/repo")))
        assertNull(resolveWorkspaceFileLocation("d:/other/a.ts", listOf("D:/repo")))
        assertNull(resolveWorkspaceFileLocation("/repo2/a.ts", listOf("/REPO")))
    }

    @Test
    fun `preserves UNC prefixes and resolves UNC root files`() {
        assertEquals("//server/share/repo", normalizeAbsolutePathForMatching("//server//share\\repo\\"))
        assertEquals("//server/share/repo", normalizeAbsolutePathForMatching("//server/share/../repo"))
        assertEquals(
            WorkspaceFileLocation("//server/share/repo", "Src/A.ts"),
            resolveWorkspaceFileLocation("//server/share/repo/./src/../Src/A.ts", listOf("//server/share/repo")),
        )
        assertEquals(
            WorkspaceFileLocation("//SERVER/share/REPO", "src/a.ts"),
            resolveWorkspaceFileLocation("//server/share/repo/src/a.ts", listOf("//SERVER/share/REPO")),
        )
    }

    @Test
    fun `preserves Windows drive root slash and resolves files directly under drive root`() {
        assertEquals("D:/", normalizeAbsolutePathForMatching("D:\\"))
        assertEquals("D:/", normalizeAbsolutePathForMatching("D:/"))
        assertEquals(
            WorkspaceFileLocation("D:/", "src/a.ts"),
            resolveWorkspaceFileLocation("D:/src/a.ts", listOf("D:\\")),
        )
    }
}
