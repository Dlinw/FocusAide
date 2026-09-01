# FocusAide

FocusAide 是一个面向 IntelliJ IDEA 的本地 EPUB 与纯文本阅读插件。它通过 IDEA 熟悉的工具窗口、文档式弹窗、补全式弹窗、编辑器行尾 inlay、分散注释 inlay 和状态栏显示阅读片段，减少在 IDE 与独立阅读器之间切换造成的注意力中断。

所有阅读界面都只能由 FocusAide 自己的 action 主动触发。插件不会注册补全候选、不会替换 Quick Documentation、不会修改源码或撤销历史，也不使用系统级全局快捷键。

## 功能

- 导入多个 DRM-free、reflowable EPUB 2 / EPUB 3 文件，解析 manifest、spine、EPUB 3 nav 与 EPUB 2 NCX。
- 支持 UTF-8、带 BOM 的 UTF-16、GB18030 TXT；低置信度文本会显示编码预览并允许手动选择。
- 使用一个应用级书库和一个活动阅读位置，在多个项目窗口之间同步。
- 保存每本书的章节、稳定文本位置和全书百分比；紧凑界面导航立即保存，工具窗口滚动约一秒后保存。
- 工具窗口支持书库过滤、目录跳转、窄宽度布局、编辑器字体族、可调字号和行距。
- 分散注释模式以只读 block inlay 将正文均匀或稳定随机地排在源码行上方，继承语言注释语法与源码缩进，不修改文件或撤销历史。
- 分散注释密度可在 10%-100% 间全局调整；动态分页按文件行数和编辑器宽度计算，并以每页 500 行为性能上限。
- EPUB 图片按正文顺序显示为可点击的注释按钮；临时图片窗口支持悬停预览、滚轮缩放、拖拽和双击复位。
- EPUB HTML/CSS 经过 allowlist 清理；脚本、表单、远程资源、嵌入字体和作者颜色会被移除。安全的本地图像会在受限预算内显示。
- 外部链接先由插件确认，再交给系统浏览器。
- IDEA 失去焦点时默认隐藏全部阅读界面；重新聚焦或重启不会自动重新显示。
- 简体中文与英文界面。

## 默认快捷键

快捷键由 IntelliJ Keymap 管理，可随时修改：

| Action | 默认快捷键 |
| --- | --- |
| 显示/隐藏当前模式 | `Ctrl+Home` |
| 切换到下一个显示模式 | `Ctrl+End` |
| 上一片段 | `Ctrl+Page Up` |
| 下一片段 | `Ctrl+Page Down` |
| 立即隐藏全部 | `Ctrl+Alt+Shift+X` |

FocusAide 设置页会显示当前 Keymap 中实际生效的快捷键，并可直接跳转到 IDEA 的 Keymap 配置。六种显示模式另有无默认绑定的直接 action，可按需分配。

## 安装与使用

1. 运行 `./gradlew buildPlugin`，或从 CI artifact 获取 ZIP。
2. 在 IDEA 中打开 `Settings | Plugins | ⚙ | Install Plugin from Disk…`，选择 `build/distributions/` 下的 ZIP。
3. 打开 FocusAide Tool Window，导入一个或多个 `.epub` / `.txt` 文件并选择书籍。
4. 使用工具窗口或专用 action 开始阅读。

优先支持 IntelliJ IDEA 2026.2.x（build 262.*），并已在 IntelliJ IDEA 2026.2（IU-262.8665.258）完成编译与自动化测试。构建使用 JDK 25；Kotlin Gradle 插件 2.3.10 由 Gradle 自动管理。开发验证命令：

```bash
./gradlew test verifyPluginProjectConfiguration buildPlugin verifyPlugin
```

CI 只在 Ubuntu 上构建一次发行 ZIP，再让 Linux x86_64、Windows x86_64 和 macOS ARM64 runner 下载同一个 artifact，从 ZIP 内的 SQLite JDBC 驱动独立建库并验证对应 native 库。

## 数据与隐私

默认数据目录为用户主目录下的 `~/.focusaide`，可在设置中安全迁移。导入文件会复制到托管书库；SQLite 保存元数据、当前书籍和进度，原始来源文件不会被修改或删除。删除书籍只删除托管副本、缓存、元数据和进度。

FocusAide 没有账号、云同步、遥测、分析或插件自行发起的更新请求，也不提供应用层加密。它只降低阅读时的界面切换和随意视觉干扰；不会、也不声称能够绕过屏幕录制、终端监控、审计工具或组织政策。请遵守适用的工作场所规则。

## 支持范围

当前开发版本只承诺 IntelliJ IDEA 2026.2.x（build 262.*），支持 macOS、Windows 和 Linux。固定版式 EPUB、DRM、脚本、多媒体、PDF/MOBI/DOCX、笔记高亮、全文搜索和自动翻页不在支持范围内。

本项目采用 [Apache License 2.0](LICENSE)。
