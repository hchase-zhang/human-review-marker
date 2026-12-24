# JetBrains 插件（预留）

[English](README.md) | 简体中文

## 状态

本目录为 Human Review Marker 未来的 JetBrains 插件预留，目标覆盖 IntelliJ
IDEA、PyCharm、GoLand 以及其他基于 IntelliJ Platform 的 IDE。目前目录仅作占位，
尚未实现 JetBrains 插件；当前唯一实现是
[`extensions/vscode/`](../../extensions/vscode/README.zh-CN.md) 中的 VS Code 系扩展。

## 实现约定

开始实现时，Kotlin/JVM 插件应放在这里，并满足以下约定：

- 只依赖 `com.intellij.modules.platform`，不依赖 Java、Python、Go 等产品特定模块，
  以便同一份插件可以加载到所有 JetBrains 系 IDE；
- 发布到 JetBrains Marketplace（所有 JetBrains IDE 共用同一个插件市场）；
- 读写 [`spec/`](../../spec/README.md) 中定义的共享存储格式，路径为
  `.human-review-marker/marks.json`；
- 行为与 VS Code 扩展使用说明保持一致。
