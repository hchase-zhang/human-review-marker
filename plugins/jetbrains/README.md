# JetBrains plugin (reserved)

English | [简体中文](README.zh-CN.md)

## Status

This directory is reserved for a future JetBrains plugin for Human Review
Marker, covering IntelliJ IDEA, PyCharm, GoLand, and other IntelliJ
Platform-based IDEs. It is intentionally empty for now; the VS Code-family
extension in [`extensions/vscode/`](../../extensions/vscode/README.md) is the
only implementation.

## Implementation notes

When implementation starts, the Kotlin/JVM plugin should live here and:

- depend only on `com.intellij.modules.platform`, with no Java, Python, Go, or
  other product-specific modules, so the same plugin loads in all JetBrains
  IDEs;
- be published to the JetBrains Marketplace, which is shared by all JetBrains
  IDEs;
- read and write the shared storage format in [`spec/`](../../spec/README.md)
  at `.human-review-marker/marks.json`;
- match the behavior documented in the VS Code extension guide.
