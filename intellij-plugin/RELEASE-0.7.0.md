# MCFPP Language Support 0.7.0

本版配套 [MCFPP 0.2.0](https://github.com/MinecraftFunctionPlusPlus/MCFPP/releases/tag/v0.2.0)。

- IDEA 和独立语言服务器支持原版数据包与资源包依赖，改进向量、枚举、注解和 NBT 投影的补全与诊断。
- IDEA 增加 Minecraft 着色器高亮、补全和跳转，更新源码测试工具和内置的 Datapack Sandbox。
- LSP 客户端可在初始化响应的 `serverInfo` 中查看服务器版本。
- 修复读取 `mcfpp.toml` 时因两个解析器使用不同 ANTLR 版本而产生的警告。

| 下载 | 安装与使用 |
| --- | --- |
| `mcfpp-intellij-0.7.0.zip` | 在 IDEA 2025.3 或更高版本的插件设置中选择 **Install Plugin from Disk**，选中 ZIP 并重启。安装包已包含编译器和语言服务器。 |
| `mcfpp-language-server-v0.7.0.jar` | 用 JDK 25 运行 `java -jar mcfpp-language-server-v0.7.0.jar`，通过标准输入和输出连接 LSP 客户端。 |

The IDEA plugin bundles MCFPP 0.2.0 and Datapack Sandbox. It adds Minecraft shader editing and updates source test tools. Both IDEA and the standalone LSP improve vanilla pack resolution and support for vectors, enums, annotations and NBT projections. Install the ZIP from disk in IDEA or run the standalone JAR with JDK 25 over stdio.
