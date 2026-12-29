# kDart

kDart 是一个**实验性的 Kotlin 到 Dart 编译器**。它通过 [KMR](https://github.com/evil-kt/kmr) 接入 Kotlin K2 前端，用 Dart Analyzer 解析 Dart 库。两种语言的代码在同一个 Dart 运行时中执行，可以共享对象、互调函数和传递闭包。

## 目前能做什么

- 在 Kotlin 里直接[导入 Dart SDK、本地库和 pub 包](docs/imports.md)，也可以从 Dart [调用 Kotlin 函数](docs/interop.md)。
- 生成 Dart 源码，或直接写出 [Dart Kernel](docs/kernel.md)（`.dill`）。Kernel 后端支持[增量编译](docs/incremental.md)。
- 用 [kFlutter](flutter/README.md) 编写 Flutter 界面。编译器根据 Widget 构造器推导子节点和具名槽，支持状态委托、双向绑定与局部更新。
- 在 [IntelliJ IDEA 和 Android Studio](ide/intellij/README.md) 中配合官方 Kotlin 插件使用类型推断、补全和跨语言跳转。macOS 上可内嵌预览，保存 Kotlin 文件后热重载。

## 当前边界

目前只支持 Kotlin 的一部分语法，重载和协程调度仍有限制。Dart 导入尚未覆盖所有泛型约束和带具名参数的回调。Kernel 后端只支持二进制格式 141，升级 SDK 可能需要同步修改编译器。

项目仍在验证阶段，API、配置和生成结果可能变化，暂不建议用于生产环境。

## 快速体验

准备 JDK 21、Python 3.10+ 和 Dart SDK。将两个仓库放在同一父目录，首次构建需要联网下载依赖。

```sh
git clone https://github.com/evil-kt/kmr.git
git clone https://github.com/evil-kt/kDart.git
cd kDart
./kdart run examples/shelf
```

[书架示例](examples/shelf)中，Kotlin 把阅读进度改为 42 页，Dart 通过原来的对象读取新值。输出中的 `same object: true` 表示两端持有同一对象。

安装 Flutter SDK 后，可运行 `./kdart flutter test examples/counter --backend kernel` 测试[计数器](examples/counter/Counter.kt)。以上示例都在仓库内，文档中的 FlLegado 是独立的集成测试项目。

验证环境为 macOS ARM64、[KMR `bc08a70`](https://github.com/evil-kt/kmr/commit/bc08a700bcae1d99948064f1fbf22aa35a966845)、Dart 3.14.5 和 Flutter 3.50.4。可通过 `DART_SDK` 和 `FLUTTER_ROOT` 指定 SDK 路径。

[Apache License 2.0](LICENSE) · [第三方声明](THIRD_PARTY.md)
