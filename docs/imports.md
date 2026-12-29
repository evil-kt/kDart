# 从 Kotlin 直接导入 Dart

在 `pubspec.yaml` 里声明依赖，在 Kotlin 源文件中选择公开符号。默认不需要填写 `surface.json` 或编写 `external` 声明。第三方库仍由 Dart 和 Flutter 加载，Kotlin 调用原始对象。

| Kotlin 导入 | 解析入口 |
| --- | --- |
| `import dart.math.max` | `dart:math` |
| `import dart.io.File` | `dart:io` |
| `import local.catalog.lookup as findBook` | 本地 `catalog.dart`，Flutter 项目位于 `lib/` |
| `import pub.characters.Characters` | `package:characters/characters.dart` |
| `import pub.flutter.widgets.runApp` | `package:flutter/widgets.dart` |
| `import pub.material_ui.*` | `package:material_ui/material_ui.dart` 的公开名字，按 Kotlin 用法选择 |

`pub.foo` 是同名包入口的简写。子库使用点分路径，例如 `pub.flutter.services.MethodChannel`。包的实际版本由 pub 解析。缺失的包先在应用中声明，并保持 Flutter 工程的 `material_ui` 依赖。命令行的 `--offline` 需要本机已有相应版本。

## 普通 Dart 程序

[示例](../examples/transparent-vm) 通过 `catalog.dart` 转导出泛型父类的具体子类。K2 能推断 `read()` 的返回值为 `String`。可选具名参数由 Dart 求默认值，显式传入 `null` 会保留。

```kotlin
import local.catalog.lookup as findBook
import local.catalog.title
import pub.characters.Characters
import dart.math.max

fun main() {
    val book = findBook(7) ?: return
    val text: String = book.read()
    println(title(book))
    println(title(book, prefix = null))
    println(max(Characters(text).length, 2))
}
```

## Flutter

[组件示例](../examples/imports/kotlin/App.kt) 导入 Cupertino 包并使用泛型分段控件、具名构造器和回调。使用 [kFlutter 内容作用域](../flutter/README.md#从构造器推导内容作用域) 时，可以直接写 Widget 表达式，也可以为原生构造器传递子节点块和具名槽。

```kotlin
import pub.cupertino_ui.CupertinoButton
import kflutter.*
import pub.flutter.widgets.Widget

fun confirm(action: () -> Unit): Widget =
    CupertinoButton.filled(onPressed = action) { Text("确定").bold() }
```

FlLegado 保留了 `units` 对 Kotlin 源码的分组和条件平台入口。Web、IO 目标使用不同的 Dart 库。导入一个插件的 Dart API 不会自动为独立 macOS Preview 注册原生插件。

## 构建、IDE 和增量更新

1. KMR 从 Kotlin PSI 提取导入路径、别名、通配、成员访问、构造和调用参数。注释和字符串中的 import 不参与发现。
2. [Dart Analyzer 投影](../tool/imports.dart) 按真实导出元素查找声明，收集参数与返回值涉及的类型，按实例化后的父类型读取成员。Kotlin 不区分 Dart 的位置和具名参数，编译器为具名参数保留标记。建议按 Dart 原名调用具名参数。
3. [kDart 前端](../src/main/kotlin/dev/evilkt/kdart/DartSdk.kt) 将分析结果送入 K2。构建目录中的 `sdk/*.kt` 是生成的类型声明，`analyzer.json` 记录来源和未支持项。生成文件不参与版本控制。源码与 Kernel 两个后端共享这些输入。
4. 在 IntelliJ IDEA 或 Android Studio 运行 **Tools → Sync kDart Project**。增加导入、使用新的成员或更换依赖后重新同步。现有投影可用于补全、类型检查及源位置可用的跨语言跳转。缓存检查还会核对 Dart 文件、包图和 Kotlin 的导入需求。

## 边界

- Kotlin 头文件按使用需求生成，不会穷举整个依赖树。选择新成员可能触发重新分析。尚未覆盖任意泛型约束、记录类型、带具名参数或自身泛型参数的回调，以及所有扩展类型和运算符。
- Dart 的 `int` 主要映射为 Kotlin `Int`。ARGB 颜色值和毫秒时间戳等使用 `Long`。既有基础绑定和 Kernel 二进制导入仍保持各自的数值映射。
- 已配置的 `kernelLibraries` 和旧的本地 `libraries` 仍有自己的导入前缀。手动定制过的旧项目可继续使用自带的 surface。迁移时建议删除手工清单并改用 SDK 名称，如 `ColorScheme.fromSeed`、`EdgeInsets.all`、`FontWeight.w600`。
- `kdart` 内在操作仍为 `await`、`future`、`launch` 及平台标记提供 Kotlin 语义。应用私有的平台实现与 JS 宿主入口仍由应用定义。

## 验证

```sh
./kdart run examples/transparent-vm --offline
python3 tool/test_imports.py
./kdart flutter test examples/imports --offline
./kdart flutter test ../FlLegado --backend kernel --incremental --offline
./kdart flutter build ../FlLegado --backend kernel --target web --offline
```
