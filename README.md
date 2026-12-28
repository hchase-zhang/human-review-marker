# Human Review Marker

English | [简体中文](README.zh-CN.md)

**Mark the code you've actually read.**

AI writes code faster than ever, making careful review before pushing more important than ever. Human Review Marker helps you walk through the code yourself and mark the lines you've actually read. When the code changes, the affected marks disappear automatically — keeping review progress clear and honest.

**Seamless across IDEs, with real-time sync.** Install Human Review Marker in multiple supported IDEs and open the same workspace — review marks sync in real time. Start reviewing in VS Code, then continue in Cursor — your review progress follows you seamlessly.

## Supported IDEs and Roadmap

Install Human Review Marker in supported IDEs and open the same workspace to get seamless interoperability and automatic review-mark sync.

| IDE family | IDEs | Status |
|---|---|---|
| VS Code | VS Code, CodeBuddy, Cursor, Trae, VSCodium, Windsurf, etc. | Supported |
| JetBrains | IntelliJ IDEA, PyCharm, GoLand, WebStorm, etc. | Planned |
| OpenIDEA | OpenIDEA | Planned |

All VS Code-based IDEs use the same `.vsix` package — install it via **Install from VSIX...** in the Extensions view.

## Documentation

- User guide (menus, clean/dirty states and saving, external changes, multi-IDE rules): [English](docs/guides/user-guide.md) · [中文](docs/guides/user-guide.zh-CN.md)
- Design contracts for marking rules and cross-IDE sync: [docs/design/](docs/design/)
- Shared storage format and JSON Schema: [spec/README.md](spec/README.md) · [spec/marks.schema.json](spec/marks.schema.json)

## License

Licensed under the [MIT License](LICENSE).
