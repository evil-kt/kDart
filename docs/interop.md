# Kotlin 与 Dart 双向调用

[书架示例](../examples/shelf)演示 Dart 入口怎样调用 Kotlin 函数，以及 Kotlin 怎样访问同一个 Dart 对象。这里使用源码后端和显式的 `libraries` 映射。通过 `import` 直接访问 SDK、本地库和 pub 包的用法见[透明导入](imports.md)。

## 运行书架示例

将 [KMR](https://github.com/evil-kt/kmr) 检出到 `../kmr`，准备 JDK 21、Python 3.10+ 和 [Dart SDK](https://dart.dev/get-dart/archive)。本机验证环境为 macOS ARM64、Dart 3.14.5、[analyzer 14.8.0](https://pub.dev/packages/analyzer/versions/14.8.0) 和 Kotlin 2.5.0。命令会优先使用 `DART_SDK`，其次是本地 `.tools/dart-sdk` 或 PATH 上的 dart。首次运行需要下载锁定依赖，已经准备好缓存时可加 `--offline`。

```sh
./kdart run
./kdart test
./kdart build
./build/programs/shelf/shelf
```

`run` 用 Dart VM 执行，`build` 用 `dart compile exe` 构建当前平台的可执行文件，`check` 只做前端检查、代码生成和最终验证。三个命令均可传入工程目录，如 `./kdart check examples/shelf`。每次成功都会更新该工程的产物目录，只有 `build` 和端到端测试生成可执行文件。失败时保留上一批已验证的产物。

```text
海风来信 · 还在读
海风来信 · 已读 42 页
same object: true
callbacks: 43 / 84
missing: 未找到
```

[main.dart](../examples/shelf/main.dart) 调用 [Shelf.kt](../examples/shelf/Shelf.kt) 中的 `summary`，Kotlin 经导入别名 `findBook` 调用 [catalog.dart](../examples/shelf/catalog.dart) 的 `lookup`，再把图书传给 `caption`。Dart 在 `caption` 中调用 Kotlin 的 `progress`。另有四组运行时断言。

- `book::read` 把可写字段交给 Dart 和 Kotlin 共同读写，`book::title` 只提供读操作。两者指向原对象。
- Dart 创建的 Book 经过 Kotlin 的 `advance` 写回阅读进度后，原引用看到 42，Dart 的 `identical` 返回 true。
- Kotlin 的 `preview` 向 Dart 传入 Lambda，Dart 的 `main` 向 Kotlin 的 `measure` 传入闭包，两次结果分别为 43 和 84。
- 未命中时，`maybeTitle` 返回 null，`summary` 返回“未找到”。

## 从声明到运行

1. [驱动](../kdart)按 [kdart.json](../examples/shelf/kdart.json) 在全新的构建目录中复制输入。工程名称唯一，文件放在同一层，`libraries` 列出要提供给 Kotlin 的 Dart 库，`entry` 指定独立入口。手写 Dart 使用 `import 'kotlin.g.dart' as kt;`。
2. [analyze.dart](../tool/analyze.dart) 通过 `AnalysisContextCollection` 和 `getResolvedLibrary` 取得元素、类型、别名解析结果、可空性、字段权限和位置。首轮只提取公开声明，可以暂时缺少反向生成的库。边界签名应能独立确定。
3. [DartPlatform](../src/main/kotlin/dev/evilkt/kdart/DartPlatform.kt) 通过 [ServiceLoader](../src/main/resources/META-INF/services/dev.evilkt.kmr.compiler.Platform) 注册。它将解析结果投影成 Kotlin 头文件，交给 [KMR 前端入口](../src/main/kotlin/dev/evilkt/kdart/Main.kt)。头文件只用于静态分析。
4. [DartEmitter](../src/main/kotlin/dev/evilkt/kdart/DartEmitter.kt) 从 FIR 快照获得签名、调用绑定与原始位置，从 Kotlin PSI 读取表达式和函数体。只生成已支持的语句。Dart 对象直接作为参数和返回值。
5. Dart Analyzer 在新会话重新解析手写源码、生成库和入口。检查所有错误以及两轮公开签名的一致性。驱动根据实际调用目标对齐两端的源码位置，再发布结果。

### 查看生成物

以下文件位于 `build/programs/shelf/`。

| 文件 | 用途 |
| --- | --- |
| `analyzer.json` | 首轮真实 Dart 声明和字段信息 |
| `bindings/catalog.kt` | K2 消费的 Dart 头文件 |
| `kmr.json`、`fir.json` | 可复验的前端输入和 FIR 推断、诊断、引用 |
| `kotlin.g.dart` | 从 Kotlin 生成的可执行 Dart 源码 |
| `verified.json` | 最终 Analyzer 声明和解析到的跨库调用 |
| `links.json` | 两端顶层调用到原始声明的映射，采用从零开始、右端不含的 UTF-16 区间。Kotlin 目标为声明范围，Dart 目标为名称范围 |

Gradle 通过[组合构建](../settings.gradle.kts)加载同级的 `kmr`。其他位置可传入 `-PkmrDir=/path/to/kmr`，或在用户的 Gradle 属性中设置 `kmrDir`，这样 `./kdart` 调用 Gradle 时也能读取该路径。

也可以单独调用 KMR 复验。请使用 kDart 的运行类路径，避免同时加载 KMR 自带的同名示例平台 `dart-sample`。

```sh
java -cp 'build/install/kdart/lib/*' dev.evilkt.kmr.jvm.MainKt --platforms
java -cp 'build/install/kdart/lib/*' dev.evilkt.kmr.jvm.MainKt build/programs/shelf/kmr.json
```

## 书架示例的类型映射

下表适用于 `libraries` 基础绑定。按需导入的 SDK 和 pub 包有[单独的数值映射规则](imports.md#边界)。

| Dart | Kotlin |
| --- | --- |
| int | Long |
| double | Double |
| bool | Boolean |
| String | String |
| void | Unit |
| Book、Book? | dart.catalog.Book、dart.catalog.Book? |
| int Function(int) | (Long) -> Long |

基础模式支持库中声明的公开顶层函数、必填位置参数、非泛型类的公开实例字段、可空类型和简单同步回调。Kotlin 侧覆盖顶层函数、局部 val、赋值、表达式 if、部分算术和比较、字符串模板、安全访问、Elvis 与提前返回、显式参数的单表达式 Lambda。

[属性生成器](../src/main/kotlin/dev/evilkt/kdart/DartProperties.kt) 使用 KMR 的 `properties` 和 `propertyReferences`。Kotlin 的 `KProperty0<T>` 对应持有读取闭包的 Dart 对象，`KMutableProperty0<T>` 另有写入闭包。带接收者的 `book::read` 只在创建引用时求值一次。支持顶层属性、表达式 getter 和标准属性引用委托。未绑定的 `Book::read` 暂不生成 Dart。普通 Dart 工程用同一套生成流程，无需引入 Flutter 或反射运行库。

启用 SDK 导入的 Flutter 工程还支持普通 Kotlin 类、部分继承、接口、初始化、匿名函数和挂起调用，见 [DartLanguage](../src/main/kotlin/dev/evilkt/kdart/DartLanguage.kt) 和 [DartBodies](../src/main/kotlin/dev/evilkt/kdart/DartBodies.kt)。后端仍只覆盖 Kotlin 子集。重载命名、全部数值边界、任意泛型类、数据类和完整协程调度还未实现。Flutter 工程另支持所选构造器和静态工厂的具名参数、框架类型关系及 Widget 列表。普通 Dart 工程按项目自己的 pubspec 和包图解析直接导入的库。Kotlin 编译器内部 API 固定在 2.5.0。

## 验证

```sh
./gradlew test
./kdart test --offline
```

[JVM 测试](../src/test/kotlin/dev/evilkt/kdart/DartPlatformTest.kt)校验平台加载、快照版本和冲突。[端到端测试](../tool/test.py)独立复跑 KMR，对照 VM 与原生输出、别名和 UTF-16 声明位置。在临时副本中分别验证 Kotlin 调错 Dart 参数、写只读字段、Dart 调错 Kotlin 参数、访问缺失的 Kotlin 导出和未支持的 Kotlin 语法，逐次核对上一次成功构建的全部文件摘要。

## KMR 绑定与 IDE 隔离

[DartProjections](../src/main/kotlin/dev/evilkt/kdart/DartProjections.kt) 从 Analyzer 和 SDK 事实建立带库身份、所属类型、声明种类与可写性的绑定。`fir.json` 的 `external` 字段提供原始声明位置和对应使用点，供工具读取。增量快照带有 `dart.member` 载荷版本，位置随编辑更新。旧格式或不支持的版本触发重建。

IDE 同步在 IDE 系统目录内准备 Kotlin 声明，并为 `check` 创建单独的 Kernel 发布目录。命令行正常构建继续使用原有目录。插件通过 `KDART_IDE_CACHE` 只覆盖此次检查的输出根。已有构建可在启动时作为初始输入。使用以下命令离线验证，`IDEA` 指向本机 IDE 安装目录的 `Contents`。

```sh
./gradlew -PideaHome="$IDEA" :ide:intellij:test :ide:intellij:installers :ide:intellij:probeJar
python3 -B ide/intellij/smoke.py "$IDEA" --shelf --fresh
```

测试核对 Kotlin 别名到 Dart 声明、Dart 调用到 Kotlin 函数、两份文档的单次撤销、多源码根切换和普通 Kernel 产物的完整性。
