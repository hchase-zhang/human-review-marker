<a id="en"></a>

English | [简体中文](#zh-cn)

# Human Review Marker

**Mark the code you've actually read.**

AI writes code faster than ever, making careful review before pushing more
important than ever. Human Review Marker helps you walk through the code
yourself and mark the lines you've actually read. When the code changes, the
affected marks disappear automatically — keeping review progress clear and
honest.

**Seamless across IDEs, with real-time sync.** Install Human Review Marker in
multiple supported IDEs and open the same workspace — review marks sync in real
time. Start reviewing in VS Code, then continue in Cursor — your review progress
follows you seamlessly.

- **Two review states**: Reviewed (green) and Question (amber), with whole-line highlights and gutter icons.
- **Honest progress**: editing a marked line immediately removes its mark; adding or removing lines above or below only shifts it.
- **Local and private**: no accounts, no cloud, no network requests, no extra setup.

## Usage

1. Open a local file inside a project content root.
2. Select the line(s) you want to mark.
3. Run a command from the editor right-click menu:

| Command | Default shortcut | Effect |
|---|---|---|
| **Mark as Reviewed** | `Ctrl+Alt+R` (`Cmd+Alt+R` on macOS) | Marks the selected lines as Reviewed |
| **Mark as Question** | `Ctrl+Alt+Q` (`Cmd+Alt+Q` on macOS) | Marks the selected lines as Question |
| **Clear Marks in Selection** | `Ctrl+Alt+U` (`Cmd+Alt+U` on macOS) | Clears marks from the selected lines |
| **Clear All Marks in File** | — | Clears all marks in the current file |

Marking with the other state replaces the original state; adjacent marks of
the same state stay independent, and partial clears are cropped or split
automatically. Shortcuts require a text selection. Some default shortcuts may
overlap with built-in platform key bindings (such as `Ctrl+Alt+Q` and
`Ctrl+Alt+R`); to avoid conflicts, customize them in **Settings** → **Keymap**
by searching for the action names.

## Supported IDEs and Roadmap

Install Human Review Marker in supported IDEs and open the same workspace to
get seamless interoperability and automatic review-mark sync.

| IDE family | IDEs | Status |
|---|---|---|
| VS Code | VS Code, CodeBuddy, Cursor, Trae, VSCodium, Windsurf, etc. | Supported |
| IntelliJ Platform | IntelliJ IDEA, PyCharm, GoLand, WebStorm, etc. | Supported |
| OpenIDEA | OpenIDEA | Planned |
| Winc | Winc | Planned |

## Documentation

- [Install from source (ZIP), build, development, and technical reference](https://github.com/hchase-zhang/human-review-marker/blob/main/integrations/intellij/DEVELOPMENT.md)

---

<a id="zh-cn"></a>

[English](#en) | 简体中文

# Human Review Marker

**亲手读过的代码，一眼看出来。**

AI 写代码越来越快，推送前的认真审阅也因此更加重要。Human Review Marker 帮你亲手梳理代码、标出已经读过的行；代码一旦改动，受影响的标记就会自动消失，让审阅进度始终清晰、诚实。

**跨 IDE 无缝衔接，标记实时同步。** 在多个支持的 IDE 中安装 Human Review Marker 并打开同一工作区，审阅标记即可实时同步。在 VS Code 审阅到一半，切到 Cursor 接着看，审阅进度无缝跟随。

- **两种标记状态**：Reviewed（已读，绿色）和 Question（有疑问，琥珀色），支持整行高亮和行号槽图标。
- **进度诚实可靠**：编辑已标记的行会立即移除该处标记；在上方或下方增删行只会让标记随之平移。
- **纯本地、重隐私**：无需账号、无需云端、无网络请求、零额外配置。

## 使用方法

1. 打开项目内容根（content root）内的本地文件。
2. 选中要标记的一行或多行。
3. 通过编辑器右键菜单执行命令：

| 命令 | 默认快捷键 | 作用 |
|---|---|---|
| **Mark as Reviewed** | `Ctrl+Alt+R`（macOS 为 `Cmd+Alt+R`） | 将选中行标记为 Reviewed（已读） |
| **Mark as Question** | `Ctrl+Alt+Q`（macOS 为 `Cmd+Alt+Q`） | 将选中行标记为 Question（有疑问） |
| **Clear Marks in Selection** | `Ctrl+Alt+U`（macOS 为 `Cmd+Alt+U`） | 清除选中行上的标记 |
| **Clear All Marks in File** | — | 清除当前文件的全部标记 |

用另一种状态标记会覆盖原状态；相邻的同状态标记保持独立，部分清除时会自动裁剪或拆分。快捷键需在有文本选区时生效。部分默认快捷键可能与平台默认键位重叠（如 `Ctrl+Alt+Q`、`Ctrl+Alt+R`），如需避开冲突，可在 **设置** → **按键映射** 中搜索对应操作名自定义。

## 支持的 IDE 与规划

在已支持的 IDE 中安装 Human Review Marker 并打开同一工作区，即可无缝协同、自动同步审阅标记。

| IDE 系列 | IDE | 支持状态 |
|---|---|---|
| VS Code | VS Code、CodeBuddy、Cursor、Trae、VSCodium、Windsurf 等 | 已支持 |
| IntelliJ 平台 | IntelliJ IDEA、PyCharm、GoLand、WebStorm 等 | 已支持 |
| OpenIDEA | OpenIDEA | 已计划支持 |
| Winc | Winc | 已计划支持 |

## 文档

- [源码安装（ZIP）、构建测试与开发参考](https://github.com/hchase-zhang/human-review-marker/blob/main/integrations/intellij/DEVELOPMENT.md)
