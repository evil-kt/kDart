# kFlutter

kFlutter 是 kDart 仓库中的 Flutter DSL。Dart Analyzer 提供 SDK 的真实签名，KMR 通过 K2 做类型检查，kDart 将 Widget 构造和 Lambda 编译为 Dart 源码或 Kernel。构建环境见[快速体验](../README.md#快速体验)。

[日间截图](preview/day.png) · [夜间截图](preview/night.png) · [阅读页源码](../examples/reader/Reader.kt) · [最小计数器](../examples/counter/Counter.kt) · [双向绑定表单](../examples/bindings/Bindings.kt) · [阅读记录和通知源](../examples/signals/Signals.kt) · [局部更新](../examples/dynamic/Dynamic.kt)

## 用 Kotlin 生成整个应用

在保留 Flutter 的 `pubspec.yaml`、平台 Runner 和资源的工程中，Kotlin 可以直接作为入口。准备好与[计数器](../examples/counter/pubspec.yaml)一致的 Flutter 依赖，创建 `kotlin/Main.kt`。

```kotlin
import dart.kflutter.*
import pub.flutter.widgets.WidgetsFlutterBinding
import pub.flutter.widgets.runApp

fun main() {
    WidgetsFlutterBinding.ensureInitialized()
    runApp(MaterialApp(home = Scaffold(body = Text("来自 Kotlin"))))
}
```

在工程根目录加入 `kdart.json`。

```json
{
  "name": "hello",
  "layout": "flutter",
  "flutter": true,
  "entry": "main.dart",
  "kotlin": ["Main.kt"],
  "units": {"main": ["Main.kt"]}
}
```

运行 `./kdart flutter generate ../hello`。空工程无需创建 `lib/`。如果工程来自 Flutter 模板，请先将手写入口移出待生成位置，或按下一节保留它。生成器会拒绝覆盖没有生成标记的同名文件。

- Kotlin 的 import 决定 SDK 声明。编译器保留少量[语言内在操作](dsl/kdart/Interop.kt)，其余 SDK 类型和成员来自 Dart Analyzer。
- `units` 把 Kotlin 文件分配给 Dart 库。每个文件最多分配一次，未分配的文件进入 `kotlin.g.dart`。保留名 `main` 输出 `main.dart`，需要无参数、返回 Unit 的公开 `main`。其余库名使用小写字母、数字和下划线，生成 `名称.g.dart`。构建时根据实际依赖引入库。
- FlLegado 用 `domain` 承载可独立测试的模型、协议和同步逻辑。原生和浏览器各有一个 Kotlin 实现，通过 `@file:kdart.DartApi("native_io.g.dart", "native_web.g.dart")` 声明条件导入，浏览器目标使用第二个库。条件库共享同一 Kotlin 抽象类。应用 API 声明文件只允许外部函数。
- `@DartNamed` 描述具名参数，`@DartName` 映射标识符或 SDK 的限定名，`@DartJS` 描述 Web 库的外部 JS 成员。注解不接受 Dart 表达式。复杂 SDK 签名需要补充类型声明。
- 普通类、接口、可空回调、`try`、集合和 `suspend` 可用于非界面代码。`Future<T>.await()` 在挂起函数中等待 SDK 操作。用 `future { … }` 返回 Future，用 `launch { … }` 启动不等待的任务。请求取消和生命周期由调用方管理。

## 直接构建 Kernel

在 kDart 目录中用以下命令选择[实验性 Kernel 后端](../docs/kernel.md)。同一份 Kotlin DSL、状态委托和节点级局部更新可以使用两个后端。

```sh
./kdart flutter test examples/dynamic --backend kernel
./kdart flutter test ../FlLegado --backend kernel
./kdart flutter build ../FlLegado --backend kernel --target web
./kdart flutter run ../FlLegado --backend kernel --port 5204
```

`layout=flutter` 的工程写入 `build/kdart-kernel/`，保留宿主 `lib/`。Kotlin 直接写出类布局、构造器、mixin 和方法体。测试代理通过 `--import-dill` 将编译好的应用交给 Flutter 前端，并读取每个测试实际加载的库。`kotlin.g.dart` 等名字只作为库 URI 使用，不要求磁盘上有对应源码。Web 使用按构建隔离的本地 Web SDK 目录，Flutter 的工具链直接从 Kotlin 模块生成最终 JavaScript。`run` 当前提供本机 Web 预览，尚不支持设备热重载。下文未指定后端时，生成文件和运行方式描述的是默认源码后端。

## IDE 内嵌 Preview

按照 [IDE 安装说明](../ide/intellij/README.md) 配置 Kotlin 项目。在 IntelliJ IDEA 或 Android Studio 打开 **View → Tool Windows → kFlutter Preview**，点击“启动”。工具窗口使用同一个 macOS 调试引擎，保存 Kotlin 触发库热更新。可以切换预览尺寸、点击和拖动、输入文字、用滚轮或触控板双向滚动，并直接查看连续动画。点击预览使其获得键盘焦点，点击编辑器恢复代码输入。参见 [FlLegado 书架和阅读器操作](../ide/intellij/README.md#在-preview-里试读-fllegado)。独立窗口和内嵌窗口共用工程会话锁，切换前先停止上一个会话。

## macOS Preview

在 kDart 目录运行。首次解析依赖时去掉 `--offline`。省略项目路径会使用 Reader 示例。

```sh
./kdart flutter preview ../FlLegado --offline --timings
./kdart flutter preview examples/counter --offline
./kdart flutter preview examples/reader --offline
```

要求 macOS、Command Line Tools、JDK 21、Python 3.10+、Dart SDK 和带 macOS 调试引擎的 Flutter SDK。缺少引擎时执行 `flutter precache --macos`。已在 Apple Silicon、Flutter 3.50.4 上用命令行工具验证，无需启动 Xcode。

1. 编译器打开常驻 Kernel 会话，Swift 宿主加载与该会话对应的完整组件。首次启动需要编译宿主、准备 Flutter 资源与初始化 K2。
2. 修改清单里的 Kotlin 文件并保存。Preview 监听文件和目录，合并 75 ms 内的连续保存，按内容确认变化。编辑器原子替换文件或保留时间戳都可以触发更新。
3. [预览驱动](../tool/preview.py) 请求变更库，在[本机 VM](../tool/preview_vm.py) 中核对进程和模块基线，依次执行 `reloadSources` 与 `ext.flutter.reassemble`。普通函数体更新保留当前页面和状态。修改初始值时可手动重启，让初始化逻辑重新运行。
4. 编译失败会保留可运行的画面。点击工具栏的红色状态查看诊断，修复后再次保存。VM 拒绝补丁、依赖变化或基线失配时，Preview 验证完整组件并重启应用，此时运行状态会重置。

| 操作 | 方式 |
| --- | --- |
| 更新 | 保存 Kotlin 文件，或点闪电按钮、按 ⌘R |
| 重启 | 点圆形箭头、按 ⇧⌘R |
| 预览尺寸 | 拖动窗口或从工具栏选择四种尺寸。这里调整的是窗口内容区域，不模拟移动操作系统。 |
| 退出 | 关闭窗口、按 ⌘Q，或在终端按 Ctrl+C |

带 `layout=flutter` 的项目需要将 Kotlin 入口列在 `units.main` 中。非宿主示例可直接提供一个顶层 `fun App()`，由工具在构建目录生成 Kotlin 启动函数。预览不会覆盖宿主的 `lib/`。增删源码时同步更新 `kdart.json`。资源、字体、清单与原生宿主修改会触发重启。Preview 使用项目的 `build/kdart-preview/macos/` 缓存和本地临时签名，关闭窗口时释放前台编译器和临时补丁。一个项目一次只开一个窗口。

需要原生通道时，在 `kdart.json` 的 `preview.macos.sources` 中列出宿主的 Swift 文件，由这些文件提供 `PreviewPlugin.install(messenger:window:)`，返回由窗口持有的对象。`preview.macos.icon` 可指向项目内的 icns 图标。两项都可省略。当前不自动注册第三方 macOS 插件。

`--timings` 输出 `KFLUTTER_PREVIEW` 事件。普通热更新的 `totalMs` 从文件变化确认后开始，覆盖编译、VM 加载和 Flutter 重组请求，不包含保存防抖或屏幕显示帧的等待。完整协议见[增量编译](../docs/incremental.md)。

在本机执行以下回归命令会启动可见窗口，仅编辑 FlLegado 的临时副本。可选的 `--frames` 指定 Flutter Inspector 截图目录。

```sh
python3 tool/test_preview.py ../FlLegado --frames build/preview-frames
```

## 接入现有 Flutter 工程

也可以保留手写的 `lib/main.dart` 和普通 Dart 库。Kotlin 源码放在 `kotlin/` 下，`kdart.json` 位于工程根目录。

```json
{
  "name": "example",
  "layout": "flutter",
  "flutter": true,
  "kotlin": ["App.kt"],
  "libraries": ["kflutter.dart", "model.dart"],
  "entry": "main.dart"
}
```

`lib/model.dart` 可通过 `import local.model.Book` 使用。已有 Dart 入口可以继续用 `import 'kotlin.g.dart' as app;` 调用 Kotlin 入口。

```sh
./kdart flutter generate ../FlLegado --offline
./kdart flutter test ../FlLegado --offline
```

生成器复用工程的 pub 锁文件，在临时目录完成 Dart 声明发现、K2 类型检查、Dart 生成和 Analyzer 回查。默认管理 `lib/kotlin.g.dart`、`lib/kflutter.dart`、`lib/kstate.dart`，另按 `units` 发布额外库。手写文件发生冲突时停止。在 `build/kdart/` 查看 `fir.json`、`verified.json` 和 `links.json`。链接用 UTF-16 偏移，保留 Dart part 的相对路径和成员归属。工程可以照常使用 `flutter build apk` 等平台命令。

```kotlin
fun visibleChapters(names: List<String>, query: String): List<String> {
    val key = query.trim().lowercase()
    return names.filter { name -> name.lowercase().contains(key) }.take(50)
}

fun catalog(names: List<String>) = ui {
    LazyColumn(names.size, spacing = 4) { row ->
        Text(names[row]).singleLine().fillWidth()
    }
}
```

- `for (book in books)` 直接生成 Flutter 子节点。动态集合仍遵守原有作用域与布局约束。在 Dart 中返回 Widget 的函数可直接作为子节点。已有的 Widget 值也可以直接写在内容块里。
- `LazyColumn` 与 `LazyGrid` 使用 Flutter 的延迟构建器。独立滚动区需要有限高度，嵌入外层滚动区时可选 `shrinkWrap = true`，由外层负责滚动。此时构建数量可能覆盖整个内容，适合分页后的小集合。
- `when` 支持按值匹配、多个候选和条件分支。表达式形式需有 `else`。不支持类型模式、范围和守卫。集合支持 `filter`、`drop`、`take`，标签支持 `singleLine()` 和 `maxLines(n)`。布局修饰符可用 `fillWidth()`、`fillHeight()` 和 `opacity(value)`。

## 运行

在 kDart 根目录执行。需要 JDK 21、Python 3.10+、Dart SDK 和 [Flutter SDK](https://docs.flutter.dev/install/manual)。Flutter 命令优先使用 `FLUTTER_ROOT`、本地 `.tools/flutter`、PATH 中的 flutter。验证环境为 macOS ARM64、Flutter 3.50.4、Dart 3.14.5、analyzer 14.8.0、[material_ui 1.14.0](https://pub.dev/packages/material_ui/versions/1.14.0)。

```sh
./kdart flutter run --port 5200
./kdart flutter test
./kdart flutter test examples/bindings
./kdart flutter test examples/signals
./kdart flutter test examples/dynamic
./kdart flutter build
python3 flutter/verify.py
```

默认示例为拾页。`run` 默认在本机启动 web-server，也可指定 `--device chrome`。修改 Kotlin 后要重新执行命令。调试服务期间不要在另一个终端重新发布同名工程。首次使用需准备 SDK 缓存和 pub 依赖，已缓存后可加 `--offline`。

```sh
./kdart flutter check examples/counter
./kdart flutter test examples/counter
./kdart flutter run examples/counter
```

`check` 运行两端语义检查与 flutter analyze。`test` 另用真实 Flutter Widget 测试执行点击和渲染。`build` 生成带本地 CanvasKit 的 Web 发布目录。每次成功后替换 `build/programs/<name>`，失败时保留上一批产物。用以下命令预览发布版。

```sh
python3 -m http.server 5200 --bind 127.0.0.1 --directory build/programs/reader/build/web
```

## 用 DSL 写计数器

```kotlin
import dart.kflutter.*
import kflutter.*

class Counter : View() {
    private var count by state(0)

    override fun body() = ui {
        VStack(spacing = 16) {
            Text("Counter").padding(8).fontSize(26).bold()
            Button("Count: $count") { count++ }.id("add")
            if (count > 0L) {
                Button("Reset") { count = 0 }
            }
        }.padding(24).centered()
    }
}

fun App(): Widget = MaterialApp(home = Scaffold(body = Counter()))
```

复制 [计数器](../examples/counter) 后修改工程名和 Kotlin 文件即可创建另一个应用。入口仍为公开的 `fun App(): Widget`。[宿主](lib/main.dart) 调用 `runApp(kt.App())`。示例把重置按钮单独写成了一个带回调属性的子组件。

### 构建与状态

- [DSL 声明](dsl/kflutter/Ui.kt) 随 kDart 打包，自动使用当前 Flutter 工程的真实类型。K2 检查接收者、回调与泛型。
- [FlutterDsl](../src/main/kotlin/dev/evilkt/kdart/FlutterDsl.kt) 依据 FIR 绑定识别操作。每个块生成单独的控件列表。空根变成 `SizedBox.shrink()`，单个普通根直接返回，多个根按列排列。块支持开头的局部 `val` 和 `if/else`，条件分支在构建时产生或移除子控件。
- [FlutterViews](../src/main/kotlin/dev/evilkt/kdart/FlutterViews.kt) 为持有本地状态、读取环境、使用计算缓存或注册监听的 View 生成 StatefulWidget 和 State。只使用构造参数、属性引用或普通 getter 的 View 可以保持 StatelessWidget。主构造器使用公开 `val` 和位置实参。
- `fun UiScope.xxx(...)` 可以复用一组普通子节点。需要父容器能力的片段可以声明为 `fun FlexScope.xxx(...)` 或 `fun StackScope.xxx(...)`，调用时展开到当前位置。返回 Widget 的表达式可以直接混排。需要区分同名入口时可用 `import dart.kflutter.Icon as FlutterIcon`。原有 [intState、boolState 和 stringState](lib/kflutter.dart) 仍可用。

### 拥有、读取与回写

```kotlin
import dart.kflutter.*
import kflutter.*
import kotlin.reflect.KMutableProperty0

private class NameEditor(val source: KMutableProperty0<String>) : View() {
    private var name by source

    override fun body() = ui {
        TextField("Display name", ::name)
        Button("Clear") { name = "" }
    }
}

class Settings : View() {
    private var name by state("Ada")
    private var enabled by state(true)
    private val display get() = if (name == "") "Guest" else name

    override fun body() = ui {
        VStack(spacing = 12) {
            Text(display)
            NameEditor(::name)
            Toggle("Daily reminder", ::enabled)
        }
    }
}
```

| 需要传给子组件的内容 | 传参 | 子组件接收方式 |
| --- | --- | --- |
| 构建时的值 | `name` | `val name: String` |
| 最新值的读取权 | `::name` | `val source: KProperty0<String>`，在组件中写 `private val name by source` |
| 值的读写权 | `::name` | `val source: KMutableProperty0<String>`，在组件中写 `private var name by source` |
| 由拥有者决定的操作 | `{ step++ }` | `val advance: () -> Unit` |

`state(initial)` 为每个挂载实例初始化一次。在首次初始化后，新的构造参数不会覆盖已有状态。每次写入同步比较 Dart 的 `!=`，变化时只通知读取过该状态的订阅者。卸载后忽略写入。属性引用负责读写，底层的通知源负责更新。给普通顶层变量赋值不会自动刷新界面。传入新引用时，子组件读写最新的构造参数。

泛型 `state<T>` 覆盖后端已映射的类型，包括 `state<Color?>(null)`、`state(emptyList<String>())`。整数简写 `state(0)` 保持 Long。列表可用 `listOf`、`emptyList`、`+`、`.size` 和下标读取。用 `history = history + name` 替换列表。原地修改对象内部字段不会经过属性 setter。普通 `val x get() = ...` 按读取求值，不缓存。

`Toggle` 生成 SwitchListTile。`TextField` 使用[宿主控制器](lib/kflutter.dart)，切换引用时同步外部文本，内容未变时保留光标、选区和输入法组合区，卸载时释放控制器。K2 拒绝把普通值、只读属性、没有写权限或类型不匹配的引用传入可编辑控件。支持已绑定的零接收者引用。任意反射 API 和用户自定义委托的 Dart 执行不在当前范围内。

## 普通 Kotlin 表达式的局部更新

在 `ui` 中直接写字符串模板、属性、样式和条件。kDart 根据 K2 解析结果选择可能依赖状态的节点。应用代码可以省去 `Dynamic`、`Text { ... }` 和 `.foregroundColor { ... }`。

```kotlin
class Scores : View() {
    private var first by state(2L)
    private var second by state(5L)
    private var followSecond by state(false)
    private val reached by computed { first >= 5L }

    override fun body() = ui {
        VStack(spacing = 12) {
            val status = if (reached) "A reached 5" else "A below 5"
            Text("Scores")
            HStack {
                Button("A $first") { first++ }.expanded()
                Button("B $second") { second++ }.expanded()
            }
            Toggle("Follow B", ::followSecond)
            if (followSecond) {
                Text("B $second")
            } else {
                Text("A $first")
            }
            Text(status).foregroundColor(
                if (reached) Color(0xff156953L) else Color(0xff835D26L)
            )
            if (first > 0L) {
                Button("Reset A") { first = 0L }
            }
        }
    }
}
```

| 操作 | 更新范围 |
| --- | --- |
| 初始跟随 A，B 从 5 加到 6 | B 的按钮，标题和 A 的按钮保持原样 |
| 开启 Follow B | 开关与关联文本，停用的分支解除订阅 |
| 跟随 B，A 从 2 加到 3 | A 的按钮。阈值没有变化，复用状态文本与重置按钮 |
| 跟随 B，A 从 4 加到 5 | A 的按钮、状态文本和颜色 |
| 点击 Reset A | A 归零，更新状态文本和颜色，移除重置按钮及其占用的间距 |

[运行示例](../examples/dynamic/Dynamic.kt)使用 Mint 和 Iris 两个计数器。运行 `./kdart flutter run examples/dynamic --port 5203`。其中 BUILD 由[示例探针](../examples/dynamic/trace.dart)记录，表示相应 Kotlin 表达式的执行次数。标题和按钮等未显示次数的节点通过 [Widget 身份断言](../examples/dynamic/test/dynamic_test.dart)验证。

### 编译器如何选择更新位置

1. [FlutterReads](../src/main/kotlin/dev/evilkt/kdart/FlutterReads.kt) 通过源码区间和解析后的引用目标区分委托字段、局部变量、getter 和 Kotlin 帮助函数。同名变量按各自声明处理。事件 Lambda 中的读取留在事件发生时，直接传 `::name` 也不会提前读取 name 的值。
2. [FlutterDsl](../src/main/kotlin/dev/evilkt/kdart/FlutterDsl.kt) 生成可独立更新的文本、图标、按钮、原生节点、子组件调用和修饰符。文字和文字样式在同一个节点求值。单独变化的布局包装可以复用原来的 child。
3. 可追踪的局部 `val` 在原声明处求值。多个消费者共享结果，分别订阅实际读到的状态。首次构建依次执行表达式，挂载时复用已有结果。静态路径没有读到通知源时，直接使用普通 Widget。
4. 普通 `if` 和布局片段可以贡献零个或多个子节点。父布局保留直接子节点和原来的 Flex、Stack 约束。条件未翻转时复用已选分支，结构改变时只替换相应的一段子节点。

### 适用边界

- 事件闭包捕获的快照、包含显式写入的表达式和无法安全拆解的局部计算保留原求值范围，可能使外层重建。建议让构建表达式保持纯计算，副作用放在事件、`watch` 或 `effect` 中。
- 父组件传入新配置、主题或继承环境改变时，Flutter 可以重新构建后代。局部更新针对构建范围，布局和绘制仍由 Flutter 调度。该优化用于 kFlutter DSL 内，不改变普通 Dart 工程。
- 原有 `Dynamic { ... }` 继续用来显式合并一组节点，组内保留手动更新范围。它接收独立的 `UiScope`，父容器专属操作写在外面，如 `Dynamic { … }.expanded()`。单独的文本和颜色 Lambda 也继续支持。

### 订阅与清理

[运行时](lib/kstate.dart)为每个挂载的 `KDynamic` 保存独立的订阅集合。每次成功构建按实际执行路径增删监听，内层构建与外层隔离，卸载时释放。状态多次写入由 Flutter 合并调度。帧内恢复原值、或 computed 重新求值后结果相同时，可以返回原 Widget，跳过 Kotlin 内容块和下层更新。手写 Dart ChangeNotifier 只能报告对象变化，读取同一个对象的块都可能被通知。

`watch` 和 `effect` 独立调度帧尾回调。它们本身不要求整页重建，回调内的写入仍按实际读取位置通知 UI。在 View 的 `init` 或根 `ui` 开头注册，需要与动态分支同生共死时可放到该分支中的子 View。

## 通知、计算与副作用

[完整示例](../examples/signals/Signals.kt)把阅读记录写在 Kotlin 模型里，从[手写 Dart 库](../examples/signals/meters.dart)读取每日目标，并显示最近一次变化。在 kDart 根目录运行 `./kdart flutter run examples/signals --port 5202`。

```kotlin
class Book : Observable() {
    var pages by observable(0L)
    val minutes by computed { pages * 2L }

    fun advance() {
        pages += 10L
    }
}

class ReadingPanel(val target: ValueListenable<Long>) : View() {
    private val book by observed { Book() }
    private val goal by observed(target)
    private val remaining by computed {
        val gap = goal - book.pages
        if (gap > 0L) gap else 0L
    }
    private var latest by state("Ready")

    init {
        watch(book::pages) { value, old ->
            latest = "$old to $value"
        }
    }

    override fun body() = ui {
        Text("$remaining pages left")
        Text(latest)
        Button("Read") { book.advance() }
    }
}
```

| Kotlin 写法 | Flutter 行为 |
| --- | --- |
| `var x by state(value)` | 当前 View 拥有的状态。读写通过 ValueNotifier，写入相同值时跳过通知 |
| `var x by observable(value)` | 在 Observable 或 View 中创建可观察字段。模型生成 ChangeNotifier，字段更新先让计算缓存失效，再通知模型的监听器 |
| `val total by computed { ... }` | 首次读取时计算，缓存包括 null 的结果。上次实际读取的依赖发生变化后，在下次读取时重算 |
| `val x by observed(input)` | 输入是 ValueListenable 时读取它的值。输入是其他 Listenable 时保留对象和它的静态类型。借用的对象由外部释放 |
| `val x by observed { Model() }` | 每次挂载创建一个 ChangeNotifier，组件先退订，再释放其创建的对象 |
| `watch(::x) { value, old -> ... }` | 把本帧值与上一次交付的值比较。变化后在帧尾回调，参数依次为新值和旧值 |
| `effect(key) { ... }` | 在首次构建后的帧尾执行，键变化时先清理旧任务，再启动新的任务 |
| `effect { ... }` | 自动追踪执行时读取的状态或计算属性，依赖发出通知后在帧尾重跑 |

### 观察 Flutter 原生对象

[Analyzer 投影](../tool/surface.dart)校验 Flutter 的 Listenable、ChangeNotifier、ValueListenable 和 ValueNotifier 声明身份。Dart 的 `ValueListenable<int>` 映射到 Kotlin 的 `ValueListenable<Long>`。Dart 库中的非泛型通知模型也保留它实现的原生协议。示例里的 GoalStats 通过 `notifyListeners()` 更新编辑次数。

`observed(source)` 跟踪选择来源时读取的状态，构造参数变化时也会重新选择。切换来源时解除旧订阅，原生通知对象按需接入监听。请传稳定对象或返回现有对象的选择函数，如 `observed(targetFor(alternate))`。需要创建对象时使用工厂块。对原生 ValueListenable 的变化应通过 `observed` 读取。直接读取普通 Dart 字段或任意对象的 `.value` 不会自动注册原生监听器。

### 注册和清理

```kotlin
class GoalStatus(
    val source: ValueListenable<Long>,
    val start: (Long) -> Unit,
    val stop: (Long) -> Unit
) : View() {
    private val goal by observed(source)
    private var label by state("")

    override fun body() = ui {
        watch({ goal * 2L }, immediate = true) { value, _ ->
            label = "$value minutes"
        }
        effect(::goal) {
            val current = goal
            start(current)
            onDispose { stop(current) }
        }
        Text(label)
    }
}
```

- `watch` 和 `effect` 放在 View 的 `init` 块或根 `ui` 块开头，按声明顺序注册一次。条件判断写到回调内部。支持同步 Lambda。模型支持同步、非泛型、无重载的公开方法。
- `watch` 也可以接收 getter。默认跳过初始值，`immediate = true` 首帧用相同的新旧值调用。一次构建前多次写入会合并，最终回到原值则跳过。比较遵循 Dart 的 `==`。回调读取到的其他字段不会成为 watch 源。
- `effect(::goal)` 读取引用当前的值。清理函数想保留上次的键时，像示例一样显式保存局部变量。卸载时按注册的逆序清理，未执行的帧尾任务自动失效。无键 effect 应避免写回自己追踪的状态。
- [运行时](lib/kstate.dart)在同步求值时记录实际读取的通知源。切换分支后移除不再读取的依赖。构造参数与继承环境的变化也会使相关 View 的计算缓存失效。计算块应保持纯函数语义，普通 getter 每次读取都会执行。异步依赖收集、任意可变对象的深层侦测和跨进程状态持久化均未实现。

### 环境值

```kotlin
private val DisplayName = environmentKey<String>()
private val Category = environmentKey("Reader")

private class Badge : View() {
    private val name by environment(DisplayName)
    private val kind by environment(Category)
    private val theme by environment(Theme)

    override fun body() = ui {
        Text("$kind / $name", style = theme.textTheme.titleLarge)
    }
}

fun badge(name: String) = ui {
    Badge().environment(DisplayName, name)
}
```

键定义成顶层 `val`，通过对象身份区分同类型的多个值。最近的同键提供者优先，默认值只在缺少提供者时使用，显式提供的 null 会保留。缺少必需值会报告带键名的 FlutterError。子树由 Flutter 的 InheritedModel 维护依赖。

`environment(Theme)`、`environment(CurrentLocale)`、`environment(MediaQuery)` 分别读取组件所在位置的 ThemeData、Locale 和 MediaQueryData。组件内部再覆盖主题时，用 `Themed` 或独立子组件获取下层上下文。只有依赖环境的组件才需要把本地状态初始化推迟到首次 didChangeDependencies。调试自定义清单时需保留 Locale、MediaQueryData 等 DSL 类型。

### 布局和链式修饰符

| 写法 | 行为 |
| --- | --- |
| `VStack`、`HStack`、`ZStack`、`ScrollView` | 列、行、叠放、纵向滚动，支持嵌套的内容块 |
| `Text`、`Icon` | 文本和图标 |
| `Button("Save") { … }`、`Button(action = save) { … }` | 简单标题或自定义内容。action 为 null 时禁用 |
| `padding`、`frame`、`background`、`cornerRadius`、`decoration`、`centered` | 按调用顺序从内到外包装，尺寸以逻辑像素传入 |
| `id`、`onTap` | ValueKey 和点击处理 |
| `fontSize`、`fontFamily`、`fontWeight`、`bold`、`lineHeight`、`foregroundColor` | 仅限文本，合并到 TextStyle |
| `buttonStyle` | 仅限按钮 |

通用修饰符继续用 Kotlin 的泛型扩展函数。可以像 [Reader.kt](../examples/reader/Reader.kt) 一样写自己的修饰符。

```kotlin
private fun <T : Element> T.card(fill: Color): T =
    padding(19).decoration(BoxDecoration(color = fill, borderRadius = BorderRadius.circular(18.0)))
```

在 `ui` 内，`Text("Title").card(fill).bold()` 仍能使用文本样式，按钮调用同一个 `card` 仍能用 `buttonStyle`。[类型测试](../src/test/kotlin/dev/evilkt/kdart/FlutterDslTest.kt) 同时覆盖错误接收者。样式参数请使用无副作用的表达式，叶节点样式会合并，布局包装顺序会保留。

阅读页的 `Reader` 保存主题，`ReaderPage` 保存进度，`Controls` 收到 `::step`，每次翻页都从引用读取最新进度。`Cover` 接收只读属性。[海岸插画](../examples/reader/cover.dart) 使用 Dart 的 CustomPainter，帆船位置随阅读进度变化。状态只存在内存里。

## 从构造器推导内容作用域

直接导入原生 Widget 后，在 Kotlin 调用点写内容块。K2 使用从 Dart 签名生成的重载，源码与 Kernel 后端都将这些调用还原为原始构造器和参数。原生参数形式仍然可用。

```kotlin
import kflutter.*
import pub.flutter.widgets.Widget
import pub.material_ui.AppBar
import pub.material_ui.Row
import pub.material_ui.SafeArea
import pub.material_ui.Scaffold

fun page(cover: Widget, title: String): Widget = Scaffold {
    appBar {
        AppBar {
            title { Text(title).bold() }
        }
    }
    body {
        SafeArea {
            Row(spacing = 12.0) {
                cover.padding(4)
                Text(title).expanded()
            }
        }
    }
}
```

| Dart 声明 | 内容块的含义 |
| --- | --- |
| `Widget child` | 一个子节点，可先声明局部 val。需要多个时显式使用 Row、Column 等容器 |
| `List<Widget> children` | 多个直接子节点，可使用 if、for 和 UI 片段。Flex 和 Stack 的子类型继承各自的布局作用域 |
| `Widget Function(...)` | 在 Flutter 调用 builder 时才执行。参数来自回调签名，例如 `ListView.builder(itemCount = 8) { _, i -> Text("Row $i") }` |
| 具名内容槽 | 每个槽最多填写一次，不能漏掉必填槽。类型更窄的槽保留约束，例如 `Scaffold.appBar` 需要 `PreferredSizeWidget` |

对单个内容块，编译器优先识别唯一必填的构建回调，或可独立填充的 child、children。其余组合使用具名槽。具名槽的外层只写槽调用，条件分支放进槽内。要求特殊子类型的参数不能在最外层再套 `padding` 等会改变真实类型的修饰符。更窄的列表元素类型、可选位置参数和复杂回调保留原生写法。命名构造器、普通方法和属性按 K2 解析结果识别。遇到可空 Widget，先判空或使用 `?:` 提供后备值。

为了保留原生回调调用，普通构造器中单一 builder 的 DSL 重载优先在 UI 接收者内使用。UI 外可以显式写 `content = { ... }`，或直接提供原生的 `builder = ...` 参数。事件回调不会被当成布局内容执行。旧的 `node(widget)` 已弃用，直接写 `widget` 即可。编译器仍使用 KAuto 运行时追踪状态，不需要手动添加 Dynamic。

[完整示例](../examples/imports/kotlin/App.kt) 包含具名构造器、成员调用、局部变量、when、第三方控件和列表构建。新增导入或内容调用后，在 IDE 执行 **Tools → Sync kDart Project**。构建目录中的 `analyzer.json` 会记录已选择的构造器、槽、作用域和参数来源。

```sh
# 在 kDart 仓库根目录运行
python3 tool/test_widget_content.py
./kdart flutter test examples/imports --backend source --offline
```

## 父容器限定的布局

| 最近的构建块 | 接收者 | 可用的额外操作 |
| --- | --- | --- |
| `Row`、`Column`、`HStack`、`VStack` | `FlexScope` | `expanded(flex)`、`flexible(flex, fit)`、`Spacer(flex)` |
| `Stack`、`ZStack` | `StackScope` | `positioned(...)`、`positionedFill()` |
| `ui`、`ScrollView`、按钮内容、`Themed` | `UiScope` | 普通子节点 |

```kotlin
private fun FlexScope.actions() {
    Text("Title").padding(8).expanded(flex = 2)
    Spacer()
    Text("Value").flexible(fit = FlexFit.loose)
}

fun panel(image: Widget) = ui {
    VStack {
        HStack { actions() }
        ZStack {
            image.positionedFill()
            Text("New").bold().positioned(left = 12, top = 8)
        }.frame(height = 160)
    }
}
```

`@UiDsl` 限定隐式接收者。放置操作返回 `Placed<T>`，后面仍能加 `id`，已放置的按钮也可以设置 `buttonStyle`。先做内边距、背景、主题等包装，再决定放置方式。`Text("x").expanded().padding(8)`、在 `ZStack` 里用 `expanded`、重复定位等都会在 K2 阶段失败。

生成器会检查 `positioned` 同一轴的三项冲突，以及 `Expanded(...)` 等直接传入的原生布局控件。变量中保存的任意 Widget、运行时尺寸和跨多层容器的无界约束仍由 Flutter 检查。例如在纵向滚动区中嵌套带有 Expanded 的 Column，需要为该列提供合适的高度。

## Flutter 原生样式与主题

[阅读页](../examples/reader/Reader.kt)通过 `MaterialApp(theme = ..., darkTheme = ..., themeMode = ...)` 切换两套实际的 `ThemeData`。`ColorScheme.fromSeed(...)` 对应 `ColorScheme.fromSeed`。`lightMode()`、`darkMode()`、`systemMode()` 分别对应三个 ThemeMode 常量。

```kotlin
fun heading() = ui {
    Themed { theme ->
        HStack(spacing = 8) {
            Icon(bookIcon())
            Text("Title", style = theme.textTheme.titleLarge)
                .foregroundColor(theme.colorScheme.primary)
                .bold()
        }.iconTheme(IconThemeData(size = 20.0))
    }.theme(ThemeData(colorSchemeSeed = Color(0xFF176F61L)))
}
```

`Themed` 通过 `KDynamic` 在当前树位置调用 `Theme.of(context)`。局部 `.theme(data)` 对应 `Theme(data: ..., child: ...)`。可以通过清单中的 `getters` 增加可供 Kotlin 读取的主题属性，Dart Analyzer 会核对真实类型和可空性。

| DSL | 原生行为 |
| --- | --- |
| `Text(..., style = ...)`、`.textStyle(...)` | 传入 TextStyle，后续文字修饰符按调用顺序合并并覆盖相应字段 |
| `.defaultTextStyle(style)`、`.iconTheme(data)` | 分别通过 DefaultTextStyle.merge 和 IconTheme.merge 设定子树默认值 |
| `.filledButtonTheme(style)`、`.buttonStyle(style)` | 局部 FilledButtonTheme 和单个按钮样式。显式按钮样式优先 |
| `.decoration(BoxDecoration(...))` | DecoratedBox 绘制背景与边框。需要同时裁剪子节点时再加 `.cornerRadius(...)` |

[计数器](../examples/counter/Counter.kt)还演示了 `buttonBackground(base) { pressed, hovered, focused, disabled -> ... }`。回调由原生 `WidgetStateProperty` 调用。返回 null 时先尝试基础样式，再按 Flutter 的主题规则回退。多个状态可以同时成立，优先级由回调决定。

## 接入更多控件

通过真实包路径导入构造器、静态工厂、常量及实例成员。例子见 [Cupertino 分段控件、按钮与指示器](../examples/imports/kotlin/App.kt)。已有变量、成员访问或构造结果均可直接写在 DSL 里。已有工程可以把 `seedColors(...)` 迁移到 `ColorScheme.fromSeed(...)`，把 `loose()` 改成 `FlexFit.loose`，把 `widgets(a, b)` 改成 `listOf(a, b)`。更多用法与限制见[透明导入](../docs/imports.md)。

## 验证和字体

- [阅读页测试](../examples/reader/test/reader_test.dart)验证进退、完成、重读、禁用状态、昼夜切换和窄屏滚动，渲染截图位于产物的 preview 目录。
- [计数器测试](../examples/counter/test/counter_test.dart)验证条件显示、回调连续更新、组件重建及两个实例的状态隔离。
- [表单测试](../examples/bindings/test/bindings_test.dart)覆盖连续写入、切换引用、选区与组合区、环境遮蔽、默认值和控制器释放。
- [状态测试](../examples/signals/test/signals_test.dart)覆盖缓存与分支切换、同帧合并、单独订阅、原生模型替换、效果清理和挂载时的所有权。
- [局部更新测试](../examples/dynamic/test/dynamic_test.dart)验证普通 Kotlin 表达式的求值顺序、局部计算共享、同卡片内的 Widget 复用、条件增删、分支退订和旧写法兼容。
- [绑定复验](verify.py)在已生成的阅读页上检查 Analyzer 的实际 SDK 来源，使用内存草稿验证 35 个 K2 反例，并对原生节点和冲突坐标做 4 个代码生成反例。
- 样例使用 [Noto Sans SC](https://github.com/google/fonts/tree/main/ofl/notosanssc) 的裁剪版 ShelfSans，包含本例使用的汉字及 ASCII，保留 [OFL 许可](../examples/reader/fonts/OFL.txt)。添加新文案时请提供完整字体或更新子集。
