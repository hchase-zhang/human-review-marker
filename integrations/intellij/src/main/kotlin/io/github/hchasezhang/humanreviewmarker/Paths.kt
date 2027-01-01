package io.github.hchasezhang.humanreviewmarker

/** Workspace-relative location of a source file inside one content root. */
data class WorkspaceFileLocation(
    val owningRootPath: String,
    val relativePath: String,
)

/** Converts platform separators to POSIX separators and collapses duplicate slashes. */
fun normalizeAbsolutePathForMatching(rawPath: String): String {
    val forwardSlashes = rawPath.replace('\\', '/')
    val collapsed = StringBuilder(forwardSlashes.length)
    for (character in forwardSlashes) {
        if (character == '/' && collapsed.isNotEmpty() && collapsed.last() == '/') {
            continue
        }
        collapsed.append(character)
    }
    var normalized = collapsed.toString()
    while (normalized.length > 1 && normalized.endsWith('/')) {
        normalized = normalized.dropLast(1)
    }
    return normalized
}

private fun isPathAtOrUnderNormalizedPath(path: String, basePath: String): Boolean {
    if (path == basePath) {
        return true
    }
    val prefix = if (basePath.endsWith('/')) basePath else "$basePath/"
    return path.startsWith(prefix)
}

/**
 * Returns the outermost content root that contains [absolutePath], using
 * directory-boundary-aware matching. Nested or overlapping content roots
 * therefore assign each file to a single owner, and files outside every root
 * return null.
 */
fun selectOwningRootPath(absolutePath: String, contentRootPaths: List<String>): String? {
    val normalizedPath = normalizeAbsolutePathForMatching(absolutePath)
    var owningRoot: String? = null
    for (contentRootPath in contentRootPaths) {
        val normalizedRoot = normalizeAbsolutePathForMatching(contentRootPath)
        if (!isPathAtOrUnderNormalizedPath(normalizedPath, normalizedRoot)) {
            continue
        }
        if (owningRoot == null || normalizedRoot.length < owningRoot.length) {
            owningRoot = normalizedRoot
        }
    }
    return owningRoot
}

/**
 * Returns the root-relative POSIX path for a file strictly inside
 * [owningRootPath], or null when the file is outside it or is the root itself.
 */
fun workspaceRelativePosixPath(absolutePath: String, owningRootPath: String): String? {
    val normalizedPath = normalizeAbsolutePathForMatching(absolutePath)
    val normalizedRoot = normalizeAbsolutePathForMatching(owningRootPath)
    if (normalizedPath == normalizedRoot || !isPathAtOrUnderNormalizedPath(normalizedPath, normalizedRoot)) {
        return null
    }
    val suffixStart = if (normalizedRoot.endsWith('/')) normalizedRoot.length else normalizedRoot.length + 1
    val relativePath = normalizedPath.substring(suffixStart)
    return relativePath.ifEmpty { null }
}

/** Resolves an absolute path to its owning content root and POSIX relative path. */
fun resolveWorkspaceFileLocation(absolutePath: String, contentRootPaths: List<String>): WorkspaceFileLocation? {
    val owningRoot = selectOwningRootPath(absolutePath, contentRootPaths) ?: return null
    val relativePath = workspaceRelativePosixPath(absolutePath, owningRoot) ?: return null
    return WorkspaceFileLocation(owningRoot, relativePath)
}
