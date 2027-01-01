package io.github.hchasezhang.humanreviewmarker.editor

import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.VirtualFile
import io.github.hchasezhang.humanreviewmarker.normalizeAbsolutePathForMatching
import io.github.hchasezhang.humanreviewmarker.resolveWorkspaceFileLocation
import java.nio.file.Path

data class ResolvedWorkspaceFile(
    val rootDirectory: Path,
    val rootVirtualFile: VirtualFile,
    val relativePath: String,
)

/**
 * Maps project files to their owning content root and workspace-relative POSIX
 * path. Nested or overlapping content roots resolve to the outermost root, and
 * files outside every content root resolve to null so they are skipped.
 */
class IntelliJWorkspaceResolver(private val project: Project) {

    fun resolve(virtualFile: VirtualFile): ResolvedWorkspaceFile? {
        if (!virtualFile.isValid || virtualFile.isDirectory) {
            return null
        }
        return resolvePath(virtualFile.path)
    }

    /**
     * Resolves an absolute path string (which may refer to a missing file or a
     * directory, as in VFS event notifications) to its owning content root and
     * workspace-relative POSIX path.
     */
    fun resolvePath(rawPath: String): ResolvedWorkspaceFile? {
        val contentRoots = ProjectRootManager.getInstance(project).contentRoots
            .filter { it.isValid && it.isDirectory }
        if (contentRoots.isEmpty()) {
            return null
        }
        val rootPaths = contentRoots.map { normalizeAbsolutePathForMatching(it.path) }
        val location = resolveWorkspaceFileLocation(rawPath, rootPaths) ?: return null
        val rootVirtualFile = contentRoots.firstOrNull {
            normalizeAbsolutePathForMatching(it.path) == location.owningRootPath
        } ?: return null
        val rootDirectory = try {
            rootVirtualFile.toNioPath()
        } catch (_: Exception) {
            return null
        }
        return ResolvedWorkspaceFile(rootDirectory, rootVirtualFile, location.relativePath)
    }

    fun contentRootDirectories(): List<Path> {
        return ProjectRootManager.getInstance(project).contentRoots
            .filter { it.isValid && it.isDirectory }
            .mapNotNull { root ->
                try {
                    root.toNioPath()
                } catch (_: Exception) {
                    null
                }
            }
    }
}
