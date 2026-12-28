# Human Review Marker

[English](README.md) | 简体中文

**亲手读过的代码，一眼看出来。**

AI 写代码越来越快，推送前的认真审阅也因此更加重要。Human Review Marker 帮你亲手梳理代码、标出已经读过的行；代码一旦改动，受影响的标记就会自动消失，让审阅进度始终清晰、诚实。

**跨 IDE 无缝衔接，标记实时同步。** 在多个支持的 IDE 中安装 Human Review Marker 并打开同一工作区，审阅标记即可实时同步。在 VS Code 审阅到一半，切到 Cursor 接着看，审阅进度无缝跟随。

## 支持的 IDE 与规划

在已支持的 IDE 中安装 Human Review Marker 并打开同一工作区，即可无缝协同、自动同步审阅标记。

| IDE 系列 | IDE | 支持状态 |
|---|---|---|
| VS Code | VS Code、CodeBuddy、Cursor、Trae、VSCodium、Windsurf 等 | 已支持 |
| JetBrains | IntelliJ IDEA、PyCharm、GoLand、WebStorm 等 | 已计划支持 |
| OpenIDEA | OpenIDEA | 已计划支持 |

VS Code 系 IDE 共用同一个 `.vsix` 安装包，通过扩展面板「从 VSIX 安装」（Install from VSIX...）即可安装。

## 文档

- 用户指南（菜单、脏态与保存、外部变更、多 IDE 协同）：[中文](docs/guides/user-guide.zh-CN.md) · [English](docs/guides/user-guide.md)
- 跨 IDE 同步与标记规则设计契约：[docs/design/](docs/design/)
- 共享存储格式与 JSON Schema：[spec/README.md](spec/README.md) · [spec/marks.schema.json](spec/marks.schema.json)

## 许可证

本项目基于 [MIT 许可证](LICENSE) 开源。
