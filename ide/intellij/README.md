# kDart 和 kFlutter 的 IntelliJ 插件

插件与官方 Kotlin 插件一起工作。验证环境为 IntelliJ IDEA 2026.3（IU-263.7307.200）和 Android Studio 2026.2.2（AI-262.10968.63.2622.16840690）。两个 IDE 安装同一对 ZIP（KMR 0.5.0 和 kDart 0.5.0）。升级时同步更新本机 kDart 源码，CLI 和 macOS 宿主由本机目录提供。预览使用本机 macOS 调试引擎。

## 安装与首次使用

1. 按 [kDart 构建环境](../../README.md)准备本地的 kDart、KMR、JDK 21、Python 3.10+、Dart SDK 和 Flutter SDK。插件会调用本机 kDart，ZIP 不包含工具链。可直接打开仓库内的示例。外部工程可与 kDart 并排放置，或在启动 IDE 前设置 `KDART_HOME` 指向包含 `kdart` 的目录。
2. 保持内置 Java、Kotlin 插件启用。在 **Settings → Plugins → ⚙ → Install Plugin from Disk** 中，依次安装 `kmr.zip` 和 `kDart.zip`，按 IDE 提示重启。kDart 包内已包含 kFlutter 工具窗口。
3. 打开包含 `kdart.json` 的工程根目录，例如仓库内的 [examples/counter](../../examples/counter)。对自己信任的工程执行 **Tools → Sync kDart Project**。首次同步会保存本工程的草稿并运行一次增量检查。以后打开已有产物的项目时可直接加载本地声明。依赖、Dart 接口、清单或工具链变化后重新同步。
4. 在 **View → Tool Windows → kFlutter Preview** 点击“启动”。等待首帧后编辑 `Counter.kt` 里的按钮文字，保存即可触发增量更新。下拉框切换内容尺寸，点击预览可操作按钮。重载保留可兼容的状态，重启会重新执行入口。使用完毕点击“停止”或关闭项目。

可以用 IDE 的 VM 选项 `-Dkdart.home=/path/to/kDart` 指定工具目录。缓存齐全时可加 `-Dkdart.offline=true`。打开工程时只读取已有产物，外部进程由同步和预览操作启动。一次只运行一个项目预览会话。若独立预览已占用该工程，先退出独立窗口。

## 在 Preview 里试读 FlLegado

1. 选择 390 × 760，点“打开试读书架”。滚轮和触控板可以上下滚动书架。点搜索框，用中文输入法提交“湖心”后只剩《湖心邮局》。再打一个 `q` 应显示没有匹配的书，退格后恢复。
2. 点封面进入阅读器。默认“上下”模式可连续滚动，Page Down / Page Up 滚动一屏，← / → 切换章节。Mac 紧凑键盘可以使用 Fn + ↓ / ↑。点右上角 Aa，选择“仿真”并关闭设置，横向滚动或 Shift + 滚轮可看到卷页。Esc 返回筛选后的书架。
3. 点击预览画面后，蓝色边框表示面板获得键盘焦点。输入法组合文本留在 IDE，确认后才送到 Flutter。点击代码编辑器即可继续写 Kotlin，保存仍会触发热重载。键盘动作由当前 Flutter 应用定义。

[macOS 宿主](../../flutter/macos/PreviewFrames.swift)检查 Flutter 图层的新帧，按视口逻辑尺寸通过会话专用的本地 Unix 套接字发送。画面静止时不重复传输。输入只发送到此预览进程，无需桌面录屏或辅助功能权限。传输速率上限为 60 帧/秒，实际帧率受引擎、窗口尺寸和 IDE 绘制负载影响。只覆盖 Flutter 自绘图层，独立原生视图（如嵌入式 WebView）可能无法显示。无法读取渲染层或建立连接时回退到 Flutter Inspector 快照，动画较慢。

## 编辑与导航

- [项目接入](src/main/kotlin/dev/evilkt/kdart/intellij/Project.kt) 从有效的 Kernel 输出提取 Kotlin 声明。KMR 在 IDE 系统目录的独立工作区内生成 Kotlin 声明，并注册源码根和标准库。IDE 内置 K2 直接分析未保存的源码，负责补全和诊断。请勿编辑生成的声明。
- 在 FlLegado 中查看 `ReadingRules.kt` 的 `recentBooks`，返回类型应为 `List<Book>`。输入 `book.na`、`colorScheme.onS` 或 `.fontS` 可分别验证应用类型、Flutter 主题属性和 DSL 修饰符。
- 在 `Books.kt` 的 `recentBooks` 上按 ⌘B 可跳到 Kotlin 定义。在 `Controls.kt` 的 `Text` 或 `onSurfaceVariant` 上跳转可定位到包源码。只有 [Analyzer 标记过位置](src/main/kotlin/dev/evilkt/kdart/intellij/DartOrigins.kt)且本地可读的符号才会重定向，其他符号仍可查看生成的 Kotlin 声明。
- 普通混编工程还会从 `links.json` 读取 Dart 调用 Kotlin 的记录。反向跳转要求调用和目标与同步时的文本位置匹配。改变 Dart 输入或移动目标后请重新同步。
- 目前按单个根清单接入。新增 Dart 包、导入或尚未生成的成员时，重新执行 Sync。签名和跳转来自[透明导入](../../docs/imports.md)记录的真实声明。Preview 使用本机 macOS 引擎，真机调试不在此范围内。也可以启动独立的 [macOS Preview](../../flutter/README.md#macos-preview)。

## 构建和回归

在 kDart 根目录执行。普通 CLI 构建无需设置 `ideaHome`。

```sh
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
IDEA="$HOME/Applications/IntelliJ IDEA.app/Contents"
STUDIO="$HOME/Applications/Android Studio.app/Contents"
./gradlew -PideaHome="$IDEA" :ide:intellij:installers :ide:intellij:probeJar :ide:intellij:test :kmr:ide:intellij:test
./kdart check examples/shelf --backend kernel --incremental --offline
python3 ide/intellij/smoke.py "$IDEA" --shelf --fresh
python3 ide/intellij/smoke.py "$STUDIO" --shelf --fresh

# 以下两项需要另备 FlLegado 工程
python3 ide/intellij/smoke.py "$IDEA" ../FlLegado --fresh --gui --preview
python3 ide/intellij/smoke.py "$STUDIO" ../FlLegado --fresh --gui --preview
```

安装包位于 `build/ide-plugins/`。测试入口只放在临时 IDE 配置中。带 `--fresh` 的测试使用离线缓存，在新副本执行同步。省略它时使用现有声明。测试会验证真实 K2 返回类型、草稿、诊断、补全和跳转。加上 `--gui --preview` 后要求存在实际的 IDE 工具窗口，检查保存热更新、主题切换、书架滚动、中文提交、键盘筛选与退格、切章、纵向翻页、横向仿真卷页、尺寸切换、重启后重连及退出清理。测试从 IDE 接收的正文帧中统计不同画面，截图保存在 `ide/intellij/build/preview-<产品代码>-*.png`。测试窗口和缓存与日常配置隔离。
