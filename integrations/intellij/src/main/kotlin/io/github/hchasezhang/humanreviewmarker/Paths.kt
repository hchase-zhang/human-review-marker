package io.github.hchasezhang.humanreviewmarker

/** Workspace-relative location of a source file inside one content root. */
data class WorkspaceFileLocation(
    val owningRootPath: String,
    val relativePath: String,
)

/**
 * Converts platform separators to POSIX separators, collapses duplicate
 * slashes (preserving a leading UNC `//` prefix and a drive root trailing
 * slash such as `C:/`), and resolves `.` and `..` segments lexically without
 * climbing above the root anchor.
 */
fun normalizeAbsolutePathForMatching(rawPath: String): String {
    val forwardSlashes = rawPath.replace('\\', '/')
    return when {
        isDrivePathStart(forwardSlashes) -> normalizeDrivePath(forwardSlashes)
        forwardSlashes.startsWith("//") && !forwardSlashes.startsWith("///") -> normalizeUncPath(forwardSlashes)
        forwardSlashes.startsWith('/') -> normalizePosixAbsolutePath(forwardSlashes)
        else -> normalizeRelativePath(forwardSlashes)
    }
}

private fun isDrivePathStart(path: String): Boolean {
    return path.length >= 2 && path[0].isAsciiLetter() && path[1] == ':'
}

private fun Char.isAsciiLetter(): Boolean {
    return this in 'A'..'Z' || this in 'a'..'z'
}

private fun isWindowsStyleNormalizedPath(path: String): Boolean {
    return isDrivePathStart(path) || path.startsWith("//")
}

private fun normalizeDrivePath(path: String): String {
    val drivePrefix = "${path[0]}:/"
    val remainder = path.removePrefix("${path[0]}:").trimStart('/')
    val segments = resolvePathSegments(remainder, rootAnchorCount = 0)
    return if (segments.isEmpty()) drivePrefix else "$drivePrefix${segments.joinToString("/")}"
}

private fun normalizeUncPath(path: String): String {
    val remainder = path.removePrefix("//")
    val segments = resolvePathSegments(remainder, rootAnchorCount = 2)
    return if (segments.isEmpty()) "//" else "//${segments.joinToString("/")}"
}

private fun normalizePosixAbsolutePath(path: String): String {
    val segments = resolvePathSegments(path.trimStart('/'), rootAnchorCount = 0)
    return if (segments.isEmpty()) "/" else "/${segments.joinToString("/")}"
}

private fun normalizeRelativePath(path: String): String {
    val segments = resolvePathSegments(path, rootAnchorCount = 0, allowRelativeParentSegments = true)
    return segments.joinToString("/")
}

private fun resolvePathSegments(
    rawSegmentsText: String,
    rootAnchorCount: Int,
    allowRelativeParentSegments: Boolean = false,
): MutableList<String> {
    val segments = mutableListOf<String>()
    for (segment in rawSegmentsText.split('/')) {
        when (segment) {
            "", "." -> continue
            ".." -> {
                if (segments.size > rootAnchorCount && segments.last() != "..") {
                    segments.removeAt(segments.lastIndex)
                } else if (allowRelativeParentSegments) {
                    segments.add("..")
                }
            }
            else -> segments.add(segment)
        }
    }
    return segments
}

private fun isPathAtOrUnderNormalizedPath(path: String, basePath: String): Boolean {
    val ignoreCase = isWindowsStyleNormalizedPath(basePath)
    if (path.length < basePath.length) {
        return false
    }
    if (!path.regionMatches(0, basePath, 0, basePath.length, ignoreCase)) {
        return false
    }
    return path.length == basePath.length || basePath.endsWith('/') || path[basePath.length] == '/'
}

/**
 * Returns the outermost content root that contains [absolutePath], using
 * directory-boundary-aware matching. Windows drive and UNC paths match
 * case-insensitively while POSIX paths match case-sensitively. Nested or
 * overlapping content roots assign each file to a single owner, and files
 * outside every root return null.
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
 * The relative path keeps the file's original letter casing.
 */
fun workspaceRelativePosixPath(absolutePath: String, owningRootPath: String): String? {
    val normalizedPath = normalizeAbsolutePathForMatching(absolutePath)
    val normalizedRoot = normalizeAbsolutePathForMatching(owningRootPath)
    if (
        normalizedPath.length == normalizedRoot.length ||
        !isPathAtOrUnderNormalizedPath(normalizedPath, normalizedRoot)
    ) {
        return null
    }
    val suffixStart = if (normalizedRoot.endsWith('/')) normalizedRoot.length else normalizedRoot.length + 1
    val relativePath = normalizedPath.substring(suffixStart)
    if (!isCanonicalRelativePosixPath(relativePath)) {
        return null
    }
    return relativePath
}

private fun isCanonicalRelativePosixPath(relativePath: String): Boolean {
    if (relativePath.isEmpty() || relativePath.startsWith('/') || relativePath.endsWith('/')) {
        return false
    }
    return relativePath.split('/').none { segment -> segment.isEmpty() || segment == "." || segment == ".." }
}

/** Resolves an absolute path to its owning content root and POSIX relative path. */
fun resolveWorkspaceFileLocation(absolutePath: String, contentRootPaths: List<String>): WorkspaceFileLocation? {
    val owningRoot = selectOwningRootPath(absolutePath, contentRootPaths) ?: return null
    val relativePath = workspaceRelativePosixPath(absolutePath, owningRoot) ?: return null
    return WorkspaceFileLocation(owningRoot, relativePath)
}
