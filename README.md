# Human Review Marker

English | [简体中文](README.zh-CN.md)

**Mark the code you've actually read.**

AI writes code faster than ever, so thorough review before pushing matters more than ever. Human Review Marker helps reviewers personally walk through the code and mark the lines they have actually read. When the code changes, those marks fall away — keeping review progress clear and honest.

Human Review Marker is an open-source, local-first project for human code review across IDEs. The first implementation is a VS Code extension. It uses only the standard VS Code extension API, so the same build also works in VS Code-based IDEs such as CodeBuddy, Cursor, Trae, VSCodium, and Windsurf. A JetBrains plugin for IntelliJ IDEA, PyCharm, GoLand, and other IntelliJ Platform-based IDEs is planned.

## Repository layout

```
human-review-marker/
├─ extensions/vscode/        VS Code-family extension (TypeScript)
├─ plugins/jetbrains/        Reserved for a future JetBrains plugin
└─ spec/                     Shared, IDE-neutral storage format
```

## Compatibility

| IDE | Status | Install |
|---|---|---|
| VS Code 1.85+ | Supported | Install the VSIX |
| CodeBuddy, Cursor, Trae, VSCodium, Windsurf, and other VS Code-based IDEs | Supported via the same VSIX | Install the VSIX |
| JetBrains IDEs (IntelliJ IDEA, PyCharm, GoLand, WebStorm, …) | Planned; directory reserved | — |

## Documentation

- VS Code extension guide: [English](extensions/vscode/README.md) · [简体中文](extensions/vscode/README.zh-CN.md)
- Shared storage format: [spec/README.md](spec/README.md) · [spec/marks.schema.json](spec/marks.schema.json)

## Build from source

See the [VS Code extension guide](extensions/vscode/README.md#development) for local build, test, and install instructions.

## License

[MIT](LICENSE)
