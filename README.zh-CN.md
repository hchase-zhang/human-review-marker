# Human Review Marker

[English](README.md) | 简体中文

**亲手读过的代码，一眼看出来。**

AI 写代码越来越快，推送前的认真审阅因此变得愈发重要。Human Review Marker 帮助审阅者亲手梳理代码，标出已经读过的行；代码一旦变化，标记也随之消失，让审阅进度始终清晰、诚实。

Human Review Marker 是一个面向多 IDE、本地优先的人工代码审阅开源项目。首个实现是 VS Code 扩展；它只使用标准 VS Code 扩展 API，因此同一份构建也适用于 CodeBuddy、Cursor、Trae、VSCodium、Windsurf 等基于 VS Code 的 IDE。面向 IntelliJ IDEA、PyCharm、GoLand 等 IntelliJ Platform 系 IDE 的 JetBrains 插件已预留位置，暂未实现。

## 仓库结构

```
human-review-marker/
├─ extensions/vscode/        VS Code 系扩展（TypeScript）
├─ plugins/jetbrains/        预留的 JetBrains 插件目录
└─ spec/                     跨 IDE 共用的存储格式
```

## 兼容性

| IDE | 状态 | 安装方式 |
|---|---|---|
| VS Code 1.85+ | 已支持 | 安装 `.vsix` |
| CodeBuddy、Cursor、Trae、VSCodium、Windsurf 等基于 VS Code 的 IDE | 兼容，使用同一份 `.vsix` | 安装 `.vsix` |
| JetBrains 系 IDE（IntelliJ IDEA、PyCharm、GoLand 等） | 计划支持，目录已预留 | — |

## 文档

- VS Code 扩展使用说明：[简体中文](extensions/vscode/README.zh-CN.md) · [English](extensions/vscode/README.md)
- 共享存储格式：[spec/README.md](spec/README.md) · [spec/marks.schema.json](spec/marks.schema.json)

## 从源码构建

VS Code 扩展的本地构建、测试与安装说明见[扩展文档](extensions/vscode/README.zh-CN.md#开发)。

## 许可证

[MIT](LICENSE)
