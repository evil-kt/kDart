# 增量编译

在 kDart 工程根目录运行以下命令。FlLegado 位于相邻目录。已安装匹配的 SDK 并备好 Gradle 与 pub 依赖后，可使用 `--offline`。

```sh
./kdart flutter check ../FlLegado --backend kernel --incremental --timings --offline
./kdart flutter check ../FlLegado --backend kernel --session --timings --offline
./kdart flutter test ../FlLegado --backend kernel --incremental --offline
./kdart flutter build ../FlLegado --backend kernel --target web --incremental --offline
```

也可以在 FlLegado 目录直接运行 `./fllegado check --backend kernel --incremental --offline`。普通工程及示例使用 `./kdart check examples/kernel --incremental`。

- `--incremental` 开启增量路径。也可以在 `kdart.json` 中同时启用 `"backend": "kernel"`、`"incremental": true`。未配置时保持全量编译。
- `--no-incremental` 忽略历史数据。成功后将当前目标替换为全量产物，这个目标下一次使用增量模式时会重新建立缓存。
- `--session` 用于 Kernel `check`，自动开启增量。改动编译器本身、切换 SDK 或更新分析工具后，请重启会话。
- `--timings` 在标准输出打印一行以 `KDART_STATS ` 开头的 JSON。`phases` 单位为秒。`seconds` 从准备目标工程到产物发布，命令行总耗时还包含 Python 启动、Gradle 检查和工具引导。

## 前台会话与热更新

macOS 上可直接运行 `./kdart flutter preview ../FlLegado --offline --timings`。[kFlutter Preview](../flutter/README.md#macos-preview) 自动完成下面的文件监听、补丁校验、VM 加载和 Flutter 重组流程。需要自行对接 IDE 或运行时时，可以使用前台协议。

运行上面的 `--session` 命令。首次检查完成后，每次保存源码都可以向同一个进程发送一行命令。

| 输入 | 输出与生命周期 |
| --- | --- |
| `delta` | 生成本轮受影响的库组成的 `delta.dill` 和可独立校验的 Kotlin `module.dill`。不重新写入已发布的完整 `app.dill`。 |
| `check` 或回车 | 校验并原子发布完整 `app.dill`、K2 报告、语义 IR、导航和磁盘缓存。如果输入仍等于最后一次成功的补丁，可以直接沿用模块和前端结果。 |
| `quit`、`exit` 或关闭输入 | 结束前台进程并清理临时补丁。若希望保留最后的改动，退出前先输入 `check`。 |

用 `KDART_SESSION ok` 或 `KDART_SESSION error` 判断请求是否完成。无变化时返回 `up-to-date`，无需再次加载。独立运行的 `--incremental` 每次都要重新启动 JVM。打开新会话时即使已有有效磁盘缓存，也会为受支持的 Kotlin 入口准备好上下文，并检查内存构建与已发布产物一致。预热不会覆盖原文件。独立增量命令在本机 GraalVM JDK 21 和标识明确的 HotSpot 上使用 C1 减少启动开销。设置了 JVM 选项时保留用户配置。会话使用默认的分层编译。

### 如何消费补丁

1. 运行时先加载初始 `check` 生成的 `app.dill`。记录同目录下 `module.dill` 的 SHA-256。
2. 输入 `delta`。成功生成更新时，`KDART_DELTA` 后的 JSON 提供补丁路径 `delta`、摘要 `deltaHash`、库 URI 列表 `deltaLibraries`、完整 Kotlin 模块路径 `module` 及新旧模块摘要 `moduleHash` 和 `baseModule`。前一个更新尚未被运行时接受时不要请求下一个更新。下一次成功更新或结束会话会清理旧临时目录。
3. 确认运行时记录的摘要等于 `baseModule`。把补丁的本地文件 URI 传给目标 isolate 的 VM Service `reloadSources`，参数名为 `rootLibUri`。检查返回的 `success`。Flutter 还需调用 `ext.flutter.reassemble` 来重建界面。运行时成功应用后记录新的 `moduleHash`。命令行生成补丁，是否应用由运行时客户端决定。
4. Kotlin 编译出错时保留上一次成功结果。补丁链不匹配、VM 拒绝重载或需要重新初始化全局状态时，用 `check` 获取完整应用，重启运行时。发生平台、依赖集合、库集合或入口变化时，编译器会退回完整组件并输出 `KDART_RESTART`。

目前仅支持 Kotlin 入口的 VM 与 Flutter 调试组件。手写 Dart 入口、循环 Dart 依赖、Web、AOT 和强制 SDK 验证走完整组件。每次替换的最小单位是一个 Dart 库。一个方法体变化时仍需编码它所在的库。增量组件保留入口规范名，即使本轮无需替换入口库。

[本地热重载回归](../tool/test_delta.py) 展示了 VM Service 协议的完整调用顺序。测试在回环地址使用随机端口和 VM 默认认证。它先在同一 isolate 验证方法和调用方连续更新，再通过 `flutter_tester` 运行 FlLegado，在登录页修改标题并检查重绘后的渲染树。测试使用独立的空配置目录。

### 复测数据

[正式计时和产物摘要](benchmarks/fllegado-live.json) 由 [会话基准脚本](../tool/benchmark_session.py) 在 macOS ARM64、GraalVM JDK 21、Kotlin 2.5.0 和 Flutter 3.50.4 上离线采集。每个模式使用独立的 JVM，会话启动后先做两次预热编辑。表中是从发送请求到收到 `KDART_SESSION ok` 的中位数。旧数据每项 3 轮，本轮每项 6 轮。加速倍数只比较完整检查。

| 编辑 | 原会话 | 当前 `check` | 完整检查提速 | 当前 `delta` |
| --- | ---: | ---: | ---: | ---: |
| 没有改动 | 404 ms | 53 ms | 7.63× | 30 ms |
| 函数体由 `take(5)` 改为 `take(6)` | 2,946 ms | 378 ms | 7.79× | 239 ms |
| 增加默认参数 `limit: Int = 6` | 2,894 ms | 565 ms | 5.12× | 398 ms |
| 恢复原签名和函数体 | 2,990 ms | 573 ms | 5.22× | 382 ms |

- 函数体编辑的完整检查范围为 345–428 ms，库增量为 229–263 ms。K2 重新解析 1 份输入，复用另外 58 份 FIR。Kernel 生成 1 个方法体，复用 811 个。签名编辑重新分析调用者 `Books.kt` 和声明文件 `ReadingRules.kt`，重新生成 2 个方法体。
- 再连续编辑 8 个不同数值，包含多次增加或减少位数，完整检查中位数为 401 ms，库增量为 265 ms。这些数值均未用于预热。最终一次从补丁发布完整应用耗时 305 ms，复用所有实现。
- 原应用 `app.dill` 约 42.4 MiB。函数体补丁仅包含 `package:fllegado/kotlin.g.dart`，约 545.1 KiB。补丁耗时包含重建、写出和检查 Kotlin 模块，不包含 VM 加载、Flutter 重绘或渲染树读取。
- 两个独立会话的冷启动分别花了 25.83 s 和 25.15 s，包含准备工具和首次编译依赖。11 个全量参考版本的中位数为 29.63 s。独立 `--incremental` 命令在 6 次函数体修改中的中位数为 6.04 s，原基线为 8.48 s。需要频繁编辑时应保留会话。
- 本次测了 89 个请求或命令。11 份输入各有独立的全量参考产物。完整检查比较 `kernel.json`、`module.dill`、`app.dill`、`fir.json`、`verified.json` 和 `links.json`。库更新比较前端报告、语义 IR、完整模块以及基线摘要，并确认已发布的应用不变。额外的基准哈希对照位于计时之外。
- 会话把直接写出、回读和部分校验放入 `emit`。读写快照、导航和计算文件摘要也有并行工作。新旧 `phases` 的边界不同，应以 `wall` 做端到端比较。

### 热更新的运行时成本

以下结果来自同一机器的另一轮 `python3 tool/test_delta.py --flutter ../FlLegado`。该回归在同一个 Flutter 测试引擎中先检验分页，再执行界面更新，包含第一次编辑，独立于上面的编译基准。

- 保持 isolate 暂停，把 `lastBookPage` 的每页数量从 36 改成 24、18，最后恢复 36。每次都只更新 1 个库并保留 1,059 个库。对同一个函数传入 73，返回值依次为 2、3、4、2。三次 `reloadSources` 分别耗时 29、18、17 ms。
- 随后恢复该 isolate 并运行登录页。每次替换 `Connect.kt` 的标题，再用 `ext.flutter.reassemble` 重绘，通过 `ext.flutter.debugDumpRenderTree` 检查新文本。撤销后再核对整个 Kotlin 模块及已发布的六份产物。

| 渲染树中的标题 | 编译补丁 | 加载 | 重组并读取渲染树 | 合计约 |
| --- | ---: | ---: | ---: | ---: |
| 连接本地书架 | 343 ms | 81 ms | 188 ms | 612 ms |
| 热重载测试 | 353 ms | 82 ms | 179 ms | 614 ms |
| 登录 Legado Web | 329 ms | 82 ms | 181 ms | 592 ms |

合计包含 VM Service 返回整棵渲染树以及测试脚本查找文本的时间。测试使用 `flutter_tester` 的软件渲染，未测量手机屏幕上的帧延迟。命令本身不负责连接设备。

## 优化前的 FlLegado 0.5.2 基线

[原始样本、阶段计时和产物 SHA-256](benchmarks/fllegado-incremental.json) 来自 2026-12-27 的正式目录复测。环境为 macOS ARM64、JDK 21、Kotlin 2.5.0、Gradle 9.7.1、独立 Dart 3.14.5、Flutter 3.50.4 与内置 Dart 3.14.4，使用 Kernel 141。工具和依赖已安装，离线执行，开启默认 Kotlin 回读，未开启额外的 Dart SDK 源码验证器。

### 编辑循环

下表记录引入常驻 FIR 和库增量前的 3 轮耗时中位数。加速倍数采用对应的全量中位数除以增量或会话中位数。无改动复查使用同一份原始源码的全量编译作为对照。会话列沿用同一个前台 JVM。

| 操作 | 全量 | 增量命令 | 命令提速 | 已预热会话 | 会话相对全量 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 无改动复查 | 30.16 s | 1.40 s | 21.56× | 0.40 s | 74.70× |
| 修改函数体 | 29.34 s | 8.48 s | 3.46× | 2.95 s | 9.96× |
| 修改公开签名 | 31.81 s | 9.70 s | 3.28× | 2.89 s | 10.99× |

- 首次建立磁盘缓存的中位数为 30.37 s，同一份源码全量编译为 30.16 s。首次运行仍需分析全部声明、创建依赖组件并写入快照。
- 会话启动时在新目录完整检查一次，用时 35.47 s。之后两次预热用时 4.15 s、3.77 s，均单列在原始数据中。会话的每次请求从发送 `check` 到收到状态为止。普通命令计时从 Python 启动到命令退出，包含 Gradle 检查和构建准备。基准额外进行的哈希对照位于计时之外。
- 函数体修改把 `ReadingRules.kt` 的 `recentBooks` 从 `books.take(5)` 改成 `books.take(6)`。完整 K2 函数体检查涉及 1/35 个文件，Kernel 生成 1 个实现、复用 811 个。普通增量命令的范围为 8.34–9.33 s，全量为 28.60–30.89 s。两者中位数相差 71.1%。
- 签名修改给同一个函数增加 `limit: Int = 6` 并使用 `books.take(limit)`。K2 检查 `ReadingRules.kt` 和 `Books.kt`，Kernel 重做声明与调用方的 2 个实现、复用 810 个，其中 9 个需要平移源码位置。普通增量命令的范围为 9.03–9.84 s，全量为 29.36–37.38 s。

### 测试与 Web 发布

下表每种模式各测 1 次，用于判断编译以外的开销。结果只代表这台机器和这组编辑。

| 操作 | 全量 | 增量 | 相对全量 |
| --- | ---: | ---: | ---: |
| 运行 57 项测试，未改动 | 50.62 s | 18.54 s | 2.73× |
| 运行 57 项测试，修改后 | 49.98 s | 31.84 s | 1.57× |
| Web 发布，首次建立缓存 | 58.80 s | 59.39 s | 0.99× |
| Web 发布，未改动 | 58.80 s | 2.08 s | 28.22× |
| Web 发布，修改后 | 55.68 s | 33.47 s | 1.66× |

每次测试都执行 57 项用例，并核对 7 个测试入口各自加载了 811 个非入口实现。Web 代码修改后，Kernel 复用 815/816 个实现，Flutter Web 编译和入口合并仍耗时 21.59 s。复验比较了 `main.dart.js` 及其源码映射。Flutter 自动生成的构建编号和 Service Worker 版本不参与字节相等判断。计时副本与 SDK 分属不同目录，外部依赖使用绝对路径。对相邻目录构建时 dart2js 生成的相对路径，后端会从原始编译目录重新定位，保持源码索引和偏移不变。

### 时间去了哪里

以普通命令的函数体修改为例。下列各阶段独立取中位数，包含时间边界附近的必要准备工作，不能简单相加来还原整次运行。`bindings` 对应 Dart API 绑定，`host` 对应 Dart 依赖准备，`frontend` 包含 K2、类型事实快照及 Kotlin 语义 IR 的构造。

| 阶段 | 全量 | 增量命令 | 已预热会话 |
| --- | ---: | ---: | ---: |
| Dart 绑定 | 10.867 s | 0.004 s | 0.004 s |
| K2 和 Kotlin IR | 7.666 s | 5.265 s | 0.971 s |
| 依赖组件 | 5.708 s | 0.071 s | 0.074 s |
| Kernel 实现和链接 | 2.282 s | 1.009 s | 0.465 s |
| 可搬移组件 | 0.772 s | 0.248 s | 0.225 s |
| 独立回读与导航数据 | 0.626 s | 0.618 s | 0.619 s |

## 哪些工作可以复用

| 输入变化 | 处理方式 |
| --- | --- |
| 无变化 | 核对环境、输入和已发布文件的摘要。`check` 直接返回，Web `build` 还要求发布物、资源和基址匹配。 |
| 普通函数体 | 会话中复用未改 FIR、PSI 和语义 IR，检查受影响的文件。辅助函数的状态读取会使对应的 Flutter 调用点重新生成 IR。按声明复用兼容的 Kernel 方法体。 |
| 普通顶层函数签名 | 检查声明文件及可能使用该名称的文件，包含别名和潜在重载。签名、默认值和常量在后端单独参与比较。 |
| 声明整体平移 | 校验所有语义字段和位置都相容后，按 UTF-16 偏移平移旧方法体与导航位置。无法证明等价时重新生成。 |
| 类布局、导入或复杂声明 | 保守地执行全模块的 K2 检查。后端仍然根据声明和依赖判断可复用的实现。 |
| Dart 输入、二进制依赖、项目清单或工具链 | 核对内容与目标环境，不兼容时丢弃对应的缓存假设。相互引用的 Dart 与 Kotlin 库重新通过 CFE 检查。 |
| Flutter 测试 | 即使完全复用应用组件也重新运行测试并检查实际加载的 Kotlin 实现数。测试失败保留上一批成功产物。 |
| 执行与预览 | VM 和 JS 可以复用链接好的组件，仍然启动程序。Web 预览会在基址与资源相同的情况下复用已验证的发布包。 |
| 仅改 Web 资源 | 更新发布包，复用已有语义 IR 和兼容的方法体。 |

### 通用部分

KMR 的 `:compiler` 用普通 Kotlin 数据结构保存符号、签名、实现、归属、位置和依赖。`IncrementalPlanner` 使用新旧两份图处理删除、重新绑定、循环以及实现内联。`:compiler:jvm` 的 `K2Incremental` 保存能够脱离 FIR 会话的函数、属性、调用、表达式类型、诊断和引用。独立命令在整个模块上执行声明解析和必要的隐式类型推断。会话通过 `K2LiveSession` 保留 FIR 基准及标准库。`parsed` 是实际重新解析的文件列表，包含头文件。`reusedFir` 是复用数量。`checked` 记录执行完整函数体解析和诊断的应用文件，`loweredFiles` 记录重新生成语义 IR 的文件。

### Dart Kernel 部分

1. [构建记录](../tool/incremental.py) 以目标和入口隔离状态。Flutter 离线检查满足锁文件及路径限制时可以复用包解析结果。仍核对包、工具和产物。POSIX 前台会话可以按设备号、inode、纳秒级状态变化时间、修改时间及大小复用已有内容摘要，时间精度不足时重新读取。应用 Kotlin 输入和项目清单始终核对内容。
2. Dart 绑定不变时复用 Analyzer 的事实。依赖入口、平台和库集合相同时，可复用已经过 CFE 编译并由 Kotlin 链接的依赖组件。需要交给 SDK 时将路径映射到本轮工作区。Kotlin 入口可以直接写入已经重定位的组件。`reusedHost` 表示真正复用了内存中的依赖组件。
3. [增量链接器](../src/main/kotlin/dev/evilkt/kdart/kernel/IncrementalKernel.kt) 为当次构建重新建立类与成员声明，按符号从上次的 `module.dill` 解码未失效的实现。形式参数、局部引用和控制流目标保持对象身份。枚举值、常量字段与平台常量重新连接到本轮常量池。
4. [位置调整](../src/main/kotlin/dev/evilkt/kdart/kernel/SourceShift.kt) 仅用于整体平移。共享常量、局部变量反向引用和标签引用不会重复调整。
5. [IR 会话](../src/main/kotlin/dev/evilkt/kdart/KernelIrSession.kt) 记录生成 Flutter 节点时实际检查过的辅助函数和 getter，包括跨文件的间接读取。复用文件时同步恢复合成的 State 类型。签名或依赖发生变化时重新建立声明和引用关系。
6. 完整组件按磁盘实际字节回读。复用依赖的字符串与规范名时先比对原始字节和索引边界。增量库还要经过完整模块的符号、类型参数和调用检查，并独立解码补丁。设置 `KDART_VERIFY_SDK=1` 可强制完整组件走 SDK 交叉验证。Web 代码变化后仍需运行 dart2js。

缓存按项目绝对路径、目标和入口隔离，工作目录迁移后首次编译会重新建缓存。FlLegado 的原生检查在本机额外占用约 47 MiB，主要是依赖组件和 K2 快照。缓存位于对应目标目录下的 `.kdart-cache/`。它包含类型与绑定信息、实现索引和可选的依赖组件，属于本机构建数据，不随应用分发。`plan.json` 记录上一次实际编译的文件、符号失效原因、重生成与复用数量。无改动命中时不会改写已验证产物，请通过 `--timings` 查看本次状态。重复保存 Kotlin 文件或更改清单时，发布前还会核对这批输入。`relocatedBodies` 是 `reusedBodies` 的子集。检查 `status` 和 `frontendReason` 可区分工具环境变化、内容损坏、声明变化和循环链接。

## 复验

```sh
python3 tool/test_incremental.py
python3 tool/test_delta.py --flutter ../FlLegado
python3 tool/benchmark_session.py ../FlLegado --offline --rounds 6 --output session.json
python3 tool/test_fllegado_incremental.py ../FlLegado --web
python3 tool/benchmark_incremental.py ../FlLegado --rounds 3 --offline --tests --web --output result.json
```

[回归脚本](../tool/test_incremental.py) 在临时工程验证真实执行、相同时间戳的改动、签名传播、错误恢复、损坏文件、二进制替换、循环引用和强制全量编译。[Flutter 回归](../tool/test_fllegado_incremental.py) 另测条件实现、测试失败恢复、资源、Web 基址变化和外部源码映射。[基准脚本](../tool/benchmark_incremental.py) 构建独立的应用副本，不在原工程中打补丁。每轮交替安排全量与增量命令的先后顺序。全量编译和增量编译使用同一个编译器及同一套 SDK。所有结果都必须与相应的全量样本逐字节相等，包括 `kernel.json`、`module.dill`、`app.dill`、K2 报告和导航数据。Web 还核对 JS 与 source map。
