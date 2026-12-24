# Human Review Marker

[English](README.md) | 简体中文

**亲手读过的代码，一眼看出来。**

AI 写代码越来越快，推送前的认真审阅因此变得愈发重要。Human Review Marker 帮助审阅者亲手梳理代码，标出已经读过的行；代码一旦变化，标记也随之消失，让审阅进度始终清晰、诚实。

它只使用标准 VS Code 扩展 API，因此同一份构建也适用于 CodeBuddy、Cursor、Trae、VSCodium、Windsurf 等基于 VS Code 的 IDE。

- 两种状态：**Reviewed**（已读，绿色）和 **Question**（有疑问，琥珀色）。
- 整行背景高亮、行号槽（gutter）图标和滚动条标尺（overview ruler）标记。
- 标记本地保存在 `.human-review-marker/marks.json`。
- 无遥测、无网络请求、无需账号。

> 说明：扩展的命令名、设置项和提示信息目前为英文，仅文档提供中文版。

## 安装

- **本地安装（VS Code）**：从源码构建安装包（见[开发](#开发)），然后执行：

  ```powershell
  code --install-extension .\human-review-marker-0.1.0.vsix
  ```

  也可以在 VS Code 中通过 **Extensions** → `...` → **Install from VSIX...** 安装。
- **CodeBuddy、Cursor、Trae、VSCodium、Windsurf 等 VS Code 系 IDE**：使用同一份 VSIX，通过 **Install from VSIX...** 安装，或使用对应 IDE 的命令行（例如 `buddycn --install-extension .\human-review-marker-0.1.0.vsix`）。

## 使用方法

1. 打开工作区文件夹内的文件。
2. 选中需要标记的一行或多行。
3. 通过编辑器右键菜单或命令面板执行：

| 命令 | 默认快捷键 | 作用 |
|---|---|---|
| **Human Review Marker: Mark as Reviewed** | `Ctrl+Alt+R`（macOS 为 `Cmd+Alt+R`） | 把选中行设为 Reviewed。 |
| **Human Review Marker: Mark as Question** | `Ctrl+Alt+Q`（macOS 为 `Cmd+Alt+Q`） | 把选中行设为 Question。 |
| **Human Review Marker: Clear Marks in Selection** | `Ctrl+Alt+U`（macOS 为 `Cmd+Alt+U`） | 清除选中行上任意状态的标记。 |
| **Human Review Marker: Clear All Marks in File** | — | 清除当前文件的全部标记。 |

**Mark as Reviewed / Mark as Question** 总是把选中行设为对应状态。用另一种状态标记会覆盖原状态；对已经是同状态的区域重复标记不会产生变化；相邻的同状态标记会自动合并。

**Clear Marks in Selection** 清除选中行上任意状态的标记。延伸到选区外的部分会被裁剪；跨越选区中部的标记会被拆分为两个标记。

**Clear All Marks in File** 清除当前文件中的全部标记。

快捷键仅在编辑器中有选中文本（`editorHasSelection`）时生效。可在 **Keyboard Shortcuts**（`Preferences: Open Keyboard Shortcuts (JSON)`）中搜索 `reviewMarker` 修改快捷键。

如果选区结束于后一行的第 0 列，则不会包含该尾行。命令需要非空选区；没有选区时执行标记或清除命令会给出警告，不会修改任何数据。

## 内容变更如何处理

Human Review Marker 对代码变更采取刻意保守的策略：**没有 stale 或“待复查”状态**。当被标记的内容发生变化时，标记会被移除，这些行恢复无色。

每个标记保存其标记行的 SHA-256 哈希（各行以 `\n` 连接，末尾不带换行）。

文件处于打开状态时：

- 在标记**上方**或**下方**插入或删除行，标记会平移，继续指向同一段已审阅代码。
- 在标记范围末尾之后新增整行时，标记会保留（新增行不计入标记）。在最后一行末尾按 Enter 就属于这种情况。
- 在第一条标记之前插入整行时，标记会整体下移。
- 任何触及标记行的编辑——输入、拆行、删除、粘贴覆盖、格式化等——都会立即移除该标记。Question 标记同样如此。
- 整文件替换（例如某些外部重载）会移除所有与之重叠的标记。
- 撤销（`Ctrl+Z`）不会恢复因编辑而移除的标记。

当文件在扩展**未跟踪**的状态下发生变化（例如文件关闭期间磁盘内容被修改，之后重新打开）：在文件打开或保存时，每个标记都会与当前文件校验；如果记录的行号处文本已不匹配，标记会被移除。如果 VS Code 仍在运行，并通过增量编辑重载已打开的文档，标记会按照上面的实时规则平移或失效；如果文档已完全卸载（例如重启 VS Code 后）且有行插入到标记上方，标记会被移除而不是重新定位。这是有意为之：扩展绝不会把改动后的代码继续悄悄显示为已读。

当前标记文件被排除在可标记范围之外。

## 设置

| 设置项 | 默认值 | 说明 |
|---|---|---|
| `reviewMarker.reviewedColor` | `rgba(46, 160, 67, 0.18)` | Reviewed 行的背景色（任意 CSS 颜色）。 |
| `reviewMarker.questionColor` | `rgba(210, 153, 34, 0.22)` | Question 行的背景色（任意 CSS 颜色）。 |
| `reviewMarker.showLineHighlights` | `true` | 是否显示整行背景高亮。 |
| `reviewMarker.showGutterIcons` | `true` | 是否在编辑器行号槽（gutter）中显示勾选 / 问号图标。 |

`.vscode/settings.json` 示例：

```json
{
  "reviewMarker.reviewedColor": "rgba(46, 160, 67, 0.2)",
  "reviewMarker.questionColor": "rgba(210, 153, 34, 0.25)"
}
```

滚动条标尺上的标记也会使用配置的颜色。

## 存储

标记按工作区文件夹保存在本地：

```
<workspaceFolder>/.human-review-marker/marks.json
```

该路径是 IDE 中立的，其他 IDE 的插件也可以读写同一份文件，不绑定 VS Code 的 `.vscode/` 目录。

- 多根工作区中，每个工作区文件夹各自保存一个文件。
- 文件 key 是相对于工作区文件夹的 POSIX 路径（以 `/` 分隔）。
- 写入采用短暂防抖，并在扩展停用时把待写数据刷新到磁盘。
- 扩展不做任何 Git 集成，也不会同步或上传该文件。本仓库的 `.gitignore` 已忽略 `.human-review-marker/`；在你自己的项目中如需忽略，可把 `.human-review-marker/marks.json` 加入 `.gitignore`。
- 版本 1 的格式定义见 `spec/marks.schema.json`（JSON Schema）。

示例：

```json
{
  "version": 1,
  "files": {
    "src/example.ts": {
      "marks": [
        {
          "id": "d4f1c2a0-6a0e-4d3d-9a1e-1c2b3a4d5e6f",
          "startLine": 10,
          "endLine": 15,
          "state": "reviewed",
          "textHash": "sha256:…",
          "markedAt": "2026-12-24T10:00:00.000Z"
        }
      ]
    }
  }
}
```

`startLine` 和 `endLine` 从 0 开始，且为闭区间。`state` 为 `reviewed` 或 `question`。没有标记的文件条目会从文件中移除。

如果标记文件无法解析，扩展会弹出警告，并以该工作区文件夹没有标记的状态启动；下次保存会覆盖该文件。如果写入失败，会弹出错误通知，详细信息写入 **Human Review Marker** 输出通道。

## 范围与限制

已包含：

- 把选中的行区域标记为 Reviewed 或 Question；清除选区标记或当前文件全部标记。
- 可配置的颜色、整行高亮和行号槽图标。
- 基于 `.human-review-marker/marks.json` 的本地持久化、编辑时实时平移 / 失效、打开与保存时校验，以及文件重命名时迁移标记、删除时清理标记。

暂不包含：

- 文件级或目录级审阅状态、资源管理器徽标、状态栏覆盖率、跳转到下一个标记。
- 标记备注或评论、审阅报告，以及 Reviewed / Question 之外的更多状态。
- Git 集成或人与人之间共享标记。
- 远程或虚拟文档，以及工作区文件夹之外的文件。只有工作区文件夹内的本地 `file` 协议文档可以被标记；untitled 编辑器和工作区外的文件会给出警告。
- 标记或清除命令的撤销（Undo）。
- 同一个工作区文件夹同时在多个编辑器窗口或 IDE 中打开并编辑时的冲突处理。
- 非英文界面文案（目前界面字符串仅英文）。

## 开发

需要 Node.js 22.12+ 或 24+。

```powershell
cd extensions/vscode
npm install
npm run compile           # 类型检查 + esbuild
npm test                  # Vitest 单元测试
npm run test:integration  # 可选：在隔离的本机 VS Code 中运行集成测试
npm run watch             # 监听改动并重新构建
npm run package           # 生产构建并生成 VSIX 安装包
```

- `npm run test:integration` 会用临时 profile 和工作区启动本机 VS Code，验证命令、持久化、编辑平移与失效行为，然后退出。如果 VS Code 不在标准安装位置，可设置 `VSCODE_EXE`。
- 在 VS Code 中调试：把 `extensions/vscode` 作为工作区打开，按 **F5**（会以 `--profile-temp` 启动 Extension Development Host）。
- 打包时通过 `vscode:prepublish` 执行 `npm run build`（类型检查 + 压缩打包），在 `extensions/vscode/` 生成 `human-review-marker-0.1.0.vsix`。

## 隐私

扩展不包含遥测、分析或任何网络代码。它只读写你打开的工作区文件夹中的 `.human-review-marker/marks.json`，以及使用自身打包的图标。

## 许可证

MIT
