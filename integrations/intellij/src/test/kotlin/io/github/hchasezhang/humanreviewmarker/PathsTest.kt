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
}
