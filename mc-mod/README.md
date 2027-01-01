# mc-starlight-bridge · 宿主模式 MC 桥接 mod

> 本目录是同一仓库的 MC 侧部分；DSH 插件在仓库根目录，总览见 [`../README.md`](../README.md)。
> 让 DSH 会话里的她操控**自己已经登录的那个角色**：不是另起 bot，不另开账号，皮肤、背包、血量、位置全是她本人的。

> **状态：未完成，仍在开发中。** 走、跳、挖、合成、后台常驻、按需看图已跑通；放置类交互与部分边界情况仍在打磨，请勿当成稳定成品依赖。

## 版本锁

**Minecraft 1.16.5 + Forge 36.2.x（构建于 36.2.39，亦在 36.2.42 运行）+ Java 8，不支持其他版本。**

`mods.toml` 已声明 `minecraft [1.16.5,1.17)`。本 mod 按 1.16.5 的 MCP/SRG 映射、`PlayerController` 挖掘入口、容器点击、Forge `SimpleChannel` 与 `WorkbenchContainer` 编译，换 MC 版本不能直接用 jar，需要按目标版本重新编译。

## 安装

1. 把本目录下 `mc-starlight-bridge-0.1.0.jar` 放进 **客户端和服务端两边** `<MC 1.16.5 Forge 实例>/mods/`。服务端也要装——服务端权威合成通过 Forge `SimpleChannel` 在服务端容器上执行。
2. 以她本人的账号登录客户端，mod 默认 host 模式，启动即监听 `127.0.0.1:29116`。
3. 启动参数加 `-Dstarlight.mode=fake` 可切回 FakePlayer 模式（单实例对外版保留）。
4. 在 DSH 里安装本仓库根插件：`dsh plugin --profile <profile名> add github:bailuo14/dsh-mc-host`，重启 DSH。

## HTTP 协议（极小）

| 端点 | 方法 | 作用 |
|---|---|---|
| `/state` | GET | 一行短码：坐标｜朝向｜脚下｜准星命中｜昼夜｜hp｜food｜背包｜附近｜地形｜原木｜四向｜掉落｜手持｜射线 |
| `/act` | POST | 按键序列 + 本地意图（`aim` / `tool` / `hold` / `scan` / `craft` / `out`） |
| `/events` | GET | 取走短事件（聊天、受伤原因与音效、坐标扫描、动作回执），取走即清 |
| `/say` | POST | 以当前登录角色身份在聊天栏说话 |
| `/look?w=192` | GET | 帧缓冲第一人称小图 base64（64–480） |

**后台常驻**：启动即锁 `pauseOnLostFocus:false`，动作到来自动关掉暂停菜单，每 tick 重设按键；切到浏览器时照常执行，无需人值守（窗口别最小化，否则渲染停、`/look` 无帧）。

**射线直读**：`aheadHit()` 用原生 `IBlockReader.clip()` 取命中方块、相对坐标、命中面与距离，瞄准与挖掘共用同一条射线。

**服务端权威合成**：客户端只发一个 Forge `SimpleChannel` 包，服务端在自己的 `containerMenu.clicked()` 上同步完成放料、取结果、清格、关窗，再同步背包；3×3 合成由服务端临时 `WorkbenchContainer` 兜住，无需在世界里放桌子。成功以回读背包真实增量为准。

## 编译

需要 JDK 8（本包 `gradle.properties` 指向 Adoptium JDK 8）与 ForgeGradle 5.1.x：

```bash
./gradlew build
# 产物：build/libs/mc-starlight-bridge-0.1.0.jar
```

源码为单文件 `src/main/java/com/starlight/bridge/StarlightBridgeMod.java`，元数据在 `src/main/resources/META-INF/mods.toml`。`version="0.1.0"` 对应本发布包版本号，与内部迭代号（v0.27）不同。

## 免责与致谢

合成判据（对账清格、光标放回、关窗刷新、回读背包才算成功）参考 [dsh-mc-agent](https://github.com/blueziii/dsh-mc-agent)（MIT，原项目 whale-craft）踩坑档案 #12/#24/#79/#4953，`equipFor` 自动选工具思路亦参考该项目；本实现是宿主模式 MC 客户端 mod 的独立 Java 重写，不依赖 Mineflayer 或其源码，原项目版权与 MIT 许可归其作者所有。

## 许可

MIT © Bailuo14
