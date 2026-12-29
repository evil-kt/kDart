# Kotlin 直出 Dart Kernel

`--backend kernel` 与 `--backend ir` 等价。也可以在 `kdart.json` 配置 `"backend": "kernel"`，命令行优先。默认的 `source` 后端保留。内核构建失败时返回非零退出码，不切换到源码后端。

Kotlin/JVM 负责 Kotlin 程序的库、类型、构造器、成员、函数体和 `.dill` 读写。构建不再为 Kotlin 应用生成 `external` 声明、占位方法、Dart 类或 Dart 实现。Dart SDK 仍负责自己的源码、运行库、测试和最终的机器码或 JavaScript 生成。

## 从例子开始

将 `kmr` 和 `kDart` 并排放置，准备 JDK 21、Python 3.10+ 及发行版 Dart SDK，Flutter 项目还需要 Flutter SDK。路径见[主页](../README.md)。本次验证使用独立 Dart 3.14.5 和 Flutter 3.50.4 内置的 Dart 3.14.4。JavaScript 测试需要 Node.js。首次离线构建前，请先联网运行 `flutter precache` 并准备相应项目的 pub 依赖。

```sh
./kdart test examples/kernel
./kdart test examples/kernel-consumer
./kdart test examples/kernel --target js
./kdart test examples/kernel-sdk
./kdart test examples/kernel-sdk --target js
./kdart test examples/shelf --backend kernel
./kdart flutter test examples/dynamic --backend kernel

# 以下命令需要单独的 FlLegado 工程
./kdart flutter test ../FlLegado --backend kernel
./kdart flutter build ../FlLegado --backend kernel --target web
```

[翻页程序](../examples/kernel) 的入口是 Kotlin `main`。第一个命令生成 `build/kernel/page_turns/vm/module.dill`。[消费端](../examples/kernel-consumer) 直接链接这份模块，两个工程都可以拥有自己的 `Main.kt`。[混编书架](../examples/shelf) 保留真实的 Dart 入口和库，Dart 与 Kotlin 在同一个运行时内交换对象、可空值、属性引用和闭包。

## 从源码到二进制

1. 真实 Dart 库经 [Analyzer](../tool/analyze.dart) 提供边界声明。二进制依赖经 [BinaryLibraries](../src/main/kotlin/dev/evilkt/kdart/kernel/BinaryLibraries.kt) 读取。两者向 KMR 的 `DartPlatform` 提供同一类绑定信息，在 Kotlin 侧投影成 K2 可检查的头文件。
2. K2 提供解析后的引用、签名、智能转换和泛型实参，PSI 提供表达式结构。[KernelPlan](../src/main/kotlin/dev/evilkt/kdart/KernelPlan.kt) 使用 KMR 的 `ModuleIrBuilder` 建立稳定的链接身份。`kernel.json` 第 2 版把签名、实现、位置和依赖分别保存在 `files`、`bodies`、`locations`、`dependencies` 中。默认值和常量属于签名。局部函数和 Lambda 属于外层实现。
3. [KernelScope](../src/main/kotlin/dev/evilkt/kdart/kernel/Types.kt) 从真实组件读取库、导出、类层次、方法、扩展类型和重定向工厂。包括私有成员的所有链接指向规范名称。源码使用 `org-dartlang-kdart:/模块/文件.kt` 与 UTF-16 位置，临时目录的路径不参与 Kotlin 符号身份。
4. [World](../src/main/kotlin/dev/evilkt/kdart/kernel/World.kt) 先分配所有 Kotlin 库和类，再绑定父类型、接口、mixin、字段、构造器、访问器与方法签名，最后降低实现。Kotlin 从 SDK 节点读取 mixin 成员和常量构造器的初始化逻辑。匿名 mixin 应用保留私有名称的原始库和父类调用目标。
5. [KernelWriter](../src/main/kotlin/dev/evilkt/kdart/kernel/KernelWriter.kt) 直接写出模块和应用。与现有平台合并时保留平台库的字节、索引和元数据。跨库引用按规范名称重新绑定。没有 Dart 调用方的普通 Kotlin 程序直接从平台组件开始。
6. [Kotlin 回读器](../src/main/kotlin/dev/evilkt/kdart/kernel/Inspection.kt) 重新打开实际的最终文件进行验证。前台会话复用 JVM，解码结果与写入器的声明表相互独立。回读器核对源码内容、位置、符号绑定、类型参数范围、参数数量、类、构造器与实现统计。所有请求的阶段成功后才发布结果。

声明身份由模块、库、所属声明、种类和名称决定。KMR 还提供重载区分字段。kDart 目前禁止同一 Dart 作用域中会产生相同目标名称的重载。增量编译通过 `--incremental` 开启。稳定的声明身份和依赖信息用于决定哪些 Kernel 实现需要重做。详见[增量编译与 FlLegado 基准](incremental.md)。前台会话可输出按库组织的 `delta.dill`。调用方负责将补丁交给相同基线的 Dart VM，Flutter 还需执行 `ext.flutter.reassemble`。外部二进制符号的模块标识为 `dart:kernel`，键使用定义处的规范名称，包含实际库 URI、类与成员种类。Kotlin 包别名和重导出不会改变这个键。

Kotlin 可以声明带单一上界的泛型类、接口、函数和方法。前端借助 KMR 区分所属类和所属方法的类型参数，后端按作用域写入 Kernel 的类型参数表。调用时先获取接收者上经过继承替换的类型，再一次性替换类和方法的参数。这样 `Box<X>.map<Y>` 保留 `(X) -> Y` 的回调类型。`tool/test_kernel.py` 覆盖从 Kotlin 写出、Dart 实例化、第二个 Kotlin 工程仅使用模块二进制调用的完整流程。

## 直接读取已有 Kernel

```sh
./kdart kernel inspect build/kernel/page_turns/vm/module.dill
./kdart kernel inspect build/kernel/page_turns/vm/module.dill \
    --library package:page_turns/kotlin.g.dart --member pageLabel --tree
./kdart kernel inspect ../FlLegado/build/kdart-kernel/flutter/app.dill \
    --library package:fllegado/domain.g.dart --class Book --member move --tree
```

检查命令只需要已构建的 Kotlin 工具链，输出 JSON。它能逐段读取 Flutter 前端串联的组件。`--library` 使用二进制内的规范 URI，`--class` 和 `--member` 选择具体声明，`--tree` 展开可执行节点。无名构造器可以用 `--member ''` 选择。指定 `--offline` 可强制 Gradle 离线运行。

Kotlin API 的入口是 [KernelReader](../src/main/kotlin/dev/evilkt/kdart/kernel/KernelReader.kt)。`libraries` 枚举库，`load` 按 URI 读取树，`validate` 读取所有库、常量和源码表。`KernelReader.components` 支持包含多个索引的文件。节点表 [Kind](../src/main/kotlin/dev/evilkt/kdart/kernel/KernelKind.kt) 对应二进制格式 141 的标准标签、变量和整数的紧凑表示及 18 种常量。局部变量与标签使用节点身份。`Kind.fields` 公开各个节点字段的名称、顺序、线格式和可选性，`Node.visit` 可遍历子树。通过 `Node.binaryOffset` 和 `KernelReader.metadataPayload` 可按仓库名读取元数据。链接到一个已有平台时保留其二进制索引和元数据，写入器还能用 `KernelMetadata` 绑定新节点和自包含的载荷。SDK 和插件各自定义的私有编码需要相应解释器。重新编码某个独立库时不会自动搬移未知仓库中引用旧索引的载荷。

格式定义参考了 Dart SDK 的 `pkg/kernel/lib/binary/`，附 [Dart SDK 许可证](../kernel/DART-SDK-LICENSE)。

## 让 K2 使用已有模块

在 `kdart.json` 中给每个二进制库提供一个 Kotlin 导入名。`path` 相对于项目目录，`uri` 是文件内的实际库名。`show` 可选，允许只投影需要的公开声明。

```json
{
  "name": "page_consumer",
  "backend": "kernel",
  "kotlin": ["Main.kt"],
  "libraries": [],
  "kernelLibraries": {
    "pages": {
      "path": "../../build/kernel/page_turns/vm/module.dill",
      "uri": "package:page_turns/kotlin.g.dart",
      "show": ["pageLabel", "advance"]
    }
  }
}
```

```kotlin
import dart.pages.advance
import dart.pages.pageLabel

fun main() {
    val next = advance(4L) { it + 2L }
    println(pageLabel(next, "卡片"))
}
```

也可提供 Dart CFE 生成的无源码组件。二进制绑定支持普通类和泛型类、公开无名构造器、字段、getter、setter、实例方法、顶层函数、可空类型、常用集合和位置回调。K2 头文件将类的类型和构造调用分别建模，支持已选父类型和接口的泛型替换。类可通过 Dart 的 `export` 暴露，链接时仍使用其定义库。`dynamic` 在 Kotlin 边界按 `Any?` 检查。Dart `int` 在此边界按现有约定映射成 Kotlin `Long`。公开 API 引用了其他库的类型时，需要一起声明对应库。`module.dill` 只含所属模块的库，依赖的真实库必须能在目标平台或额外输入中解析。格式、SDK revision 或已知目标平台不匹配时会拒绝不兼容输入。应只编译与执行来自可信工程的依赖。

### 直接使用平台库

[几何示例](../examples/kernel-sdk) 只含 Kotlin 源文件和配置。对于 `dart:` 公共库，可以省略 `path`，编译器自动读取当前目标使用的 SDK 平台组件。`show` 限制要公开给 K2 的 API，减少无关声明的类型要求。调用和链接直接复用目标平台的声明。

```json
{
  "kernelLibraries": {
    "math": { "uri": "dart:math", "show": ["Point", "max", "sqrt", "pi"] }
  }
}
```

```kotlin
import dart.math.Point
import dart.math.max

fun main() {
    val position = Point(3L, 4L)
    println(max(position.x, position.y))
}
```

普通模块使用具体 SDK revision。发行版自带的平台文件可能在该字段写入十个零，只有由当前工具链选择的平台组件允许这种标记。一般的外部 `.dill` 仍需匹配实际 revision。

## 真实 Dart 调用方与 Flutter

- `kotlin.g.dart`、`domain.g.dart` 和 Kotlin 入口的 `main.dart` 是逻辑导入 URI。Dart 前端在二进制中查找它们。普通 Dart 工具若仅检查文件系统，无法自动解析这些虚拟库。
- [宿主驱动](../tool/kernel_host.py) 加载实际 Dart/Flutter 依赖。CFE 要求源码根时，临时文件只列 `import` 与 `export` 指令。用于依赖发现的二进制入口和指令库在最终链接前移除。通用属性引用运行库与 kFlutter 生命周期、状态运行库仍由 Dart SDK 编译。
- 相互调用的库使用 `imports.dill` 传递二进制签名。Kotlin 回调的签名需要调用方正在定义的 Dart 类时，先用类型参数记录前向引用。读取真实声明后按规范库名和类型检查每个实例化，再绑定最终的 Kotlin 入口，并保留程序自己声明的类型参数。错误类型不会静默降级。循环引用尚不支持任意跨语言泛型、依赖尚未绑定父类的类声明和需要前向引用的函数 tear-off。
- Flutter tester 通过 `--import-dill` 导入应用，测试可替代 `main`。[测试代理](../tool/kernel/test_server.dart) 转发协议，由 Kotlin 统计测试实际加载的实现，不重写 CFE 返回的二进制。
- Flutter Web 使用临时本地 Web SDK 目录，保留 SDK 原文件。Flutter 生成启动器、插件登记、资源和一次最终 JS 编译。编译器根据原始 Kotlin 组件补回 dart2js 在平台输入中省略的源码表，源映射随构建记录保存。
- 原生目标用 `--from-dill` 接入 Flutter 优化和快照阶段，依赖文件通过文件系统映射解析虚拟 Kotlin 源码路径。签名和原生 Runner 由平台工具负责。
- Flutter 的依赖文件需要能定位构建目录中的真实文件。输出 `app.dill` 和桌面 `aot.dill` 时，`KernelWriter.relocate` 将该目录中的 Dart 路径映射到 `org-dartlang-kdart:/模块/dart/…`，同时处理文件型入口的规范名。库字节、实现、索引位置和用户字符串保持原样。VM、Flutter 测试与独立回读都使用发布版组件。不同 SDK 和外部依赖的位置仍可能影响完整文件的可复现性。

## 目标与产物

普通工程和示例写入 `kDart/build/kernel/<name>/<target>/`。设置 `layout=flutter` 的宿主写入自身的 `build/kdart-kernel/<target>/`。指定 `--entry tool/xxx.dart` 或 `--test-file test/xxx.dart` 时附加入口名，便于单独检查探针。已有 `lib/` 与源码后端的报告保持独立。

| 使用场景 | 目标 | `build` 额外产物 |
| --- | --- | --- |
| Kotlin 或混合程序 | `vm` | 当前平台的本机可执行文件 |
| Kotlin 或混合程序 | `js` | `app.js` 和指回 Kotlin 的源映射 |
| Flutter 检查、组件测试 | `flutter` | Flutter 调试平台的 `app.dill` |
| Flutter Web | `web` | 含 CanvasKit 和资源的 `web/` |
| Android | `android-arm64` | 经 `gen_snapshot` 输出的 `libapp.so` |
| Android 宿主 | `android-apk` | 由工程 Android Runner 组装的 `app-release.apk` |
| macOS Apple Silicon | `macos-arm64` | `macos/` 中的 App 与 FlutterMacOS 框架 |
| iOS 设备 | `ios-arm64` | `ios/` 中的 App 与 Flutter 框架，使用原工程的部署版本 |
| Linux 或 Windows 的发布 Kernel | `linux-x64`、`linux-arm64`、`windows-x64`、`windows-arm64` | `aot.dill`，交给目标工具链继续生成机器码和 Runner |
| Flutter 工程的独立协议探针 | `vm --entry tool/probe.dart` | 仅链接探针可达的库，不能依赖 `dart:ui` |

`app.dill` 带有入口和目标依赖，Flutter 程序仍需 Flutter 引擎。`kernel.json` 是 kDart 的内部语义模型，不是 Dart VM 的程序输入。`kernel-report.json` 记录写入器、SDK、源文件与二进制依赖摘要、类与构造器数量、逐文件实现数、实际测试加载量和最终产物摘要。`bodies` 包含方法、访问器、静态初始化和有执行逻辑的构造器，简单字段绑定和合成辅助方法不单独计数。`links.json` 包含从 K2 及真实 Kernel 调用目标取得的引用。

## 验证与兼容范围

```sh
./gradlew test
python3 tool/test_kernel.py
python3 tool/test_host.py --kernel
KDART_VERIFY_SDK=1 ./kdart flutter test ../FlLegado --backend kernel
```

日常构建和检查使用 Kotlin 编解码器。最后一条命令额外启用独立的 [Dart SDK 验证器](../tool/kernel/audit.dart)。只在显式启用时，[引导脚本](../tool/kernel_sdk.py) 才可能从 Dart 官方 SDK 仓库下载与目标 revision 匹配的源码，核对固定的 SHA-256 后提取所需库到 `.tools/kernel/<revision>/`。也可把 `KDART_KERNEL_SOURCES` 指向相同 Git revision 的 SDK checkout 或缓存根目录。`--offline` 禁止这一步联网，Gradle、pub 和平台构建所需的工具也应提前准备。

二进制布局随 Dart SDK 演进。编解码器明确拒绝未知版本。能够检查 Kernel 节点不代表所有节点都能从 Kotlin 语法生成或投影为 Kotlin 头文件。Kotlin 后端仍有语言子集限制，包括声明处型变、多重上界、`reified`、数据类、任意扩展函数、完整整数溢出与协程调度语义。K2 自动投影还未覆盖任意命名构造器、泛型回调、Dart 记录和所有扩展类型。已验证本机 Dart VM 和 Flutter 测试引擎内的库替换与界面重绘，跨版本的 Flutter 工具协议与真机热重载尚未验证。
