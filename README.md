# dsh-mc-host · 让她本人去玩

> 给 DSH 里的她一副 Minecraft 里的身体：不是另起一个 bot，是操控**她自己已登录的那个角色**。
> 皮肤、背包、血量、位置，全是她本人的。

> **状态：未完成，仍在开发中。** 主体链路已跑通（走、跳、挖、合成、后台常驻、按需看图），但放置类交互与部分边界情况仍在打磨，请勿当成稳定成品依赖。

**版本锁：Minecraft 1.16.5 + Forge 36.2.x + Java 8，不支持其他版本。** 插件与配套 mod 同在此仓库，均按该版本编译。

市面上的 AI 玩 MC 插件几乎都走无头 bot：另开一个账号、另起一个角色，模型附身上去。
`dsh-mc-host` 走另一条路——配套 1.16.5 Forge mod 跑在宿主客户端，让会话里正在说话的她，直接操控她自己已经登录进服务器的角色。你在游戏里看见的就是她，不是替身。

## 仓库结构

| 路径 | 内容 |
|---|---|
| 根目录 | DSH 插件本体（`package.json` / `cordis.patch.yml` / `index.js` / `bridge.js` / 测试） |
| `mc-mod/` | 配套 Forge mod：现成 jar、单文件 Java 源码、Gradle 构建与 mod 侧说明 |

## 五个工具

| 工具 | 作用 | 返回 |
|---|---|---|
| `mc_state` | 一行状态：坐标｜朝向｜脚下｜准星命中｜昼夜｜血量｜饱食｜背包｜附近｜地形｜原木｜四向通行｜掉落｜手持｜射线 | 一行几十到两百字节 |
| `mc_act` | 按键序列 + 本地意图（`aim` / `tool` / `hold` / `scan` / `craft` / `out`） | `ok N` 或一句回执 |
| `mc_events` | 取走短事件（聊天、受伤原因、关键音效、坐标扫描、动作回执），取走即清 | 短行或 `idle` |
| `mc_say` | 以她本人的身份在聊天栏说话 | `ok` |
| `mc_look` | 按需第一人称小图（小图内联）+ 三段式感知 | 图像附件 + 文本 |

`mc_act` 的按键按字母映射：`w/s/a/d` 前后左右、`space` 跳、`shift` 潜行、`r` 疾跑、`left/right` 左右转、`up/down` 抬头低头、`use` 右键、`mine` 左键；数字是秒数，`+` 连接同时按住的键（如 `left+mine9`）。

本地意图把「试错循环」压成一句话：
- `aim <方块名>`：按坐标算出 yaw/pitch 转过去，再用准心射线验证，回 `hit dx,dy,dz` 或 `blocked by <挡路方块>`
- `tool` / `hold <物品名>`：扫全背包换上趁手工具或任意物品
- `scan <方块名>`：导出最近 5 处相对坐标
- `craft <物品名>`：服务端权威合成，材料照扣、回读背包才算成功；3×3 由服务端临时工作台兜住，无需放桌子
- `out`：水中脱困，自动找最近干地游上岸

## 三层感知

1. **常驻一行**：`/state` 把坐标、四向通行（`flat`/`step`/`wall`/`gap`）、掉落方位、手持、准心射线（`方块@dx,dy,dz 命中面 距离`）压成一行，够走、跳、绕坑、挖、捡。
2. **按需结构化数据**：`scan` 给精确坐标，`events` 给聊天、伤害原因（溺水/火烧/摔伤/怪物，靠音效诊断）与关键音效，便宜且准。
3. **按需看图**：`/look` 不禁用，但只在认建筑、颜色、画面细节等纯文本真给不出时才调一次，不每步读图。

## 关键机制

- **后台常驻**：启动即锁 `pauseOnLostFocus:false`，动作到来自动关掉暂停菜单，每 tick 重设按键；切到浏览器时 MC 照常执行，无需人守着（窗口别最小化）。
- **射线直读**：`aheadHit()` 用 MC 原生 `IBlockReader.clip()` 取命中方块、相对坐标、命中面与距离，瞄准与挖掘共用同一条射线。
- **服务端权威合成**：客户端只发一个 Forge `SimpleChannel` 包，服务端在自己的 `containerMenu.clicked()` 上同步完成放料、取结果、清格、关窗，再同步背包；零客户端窗口同步、零焦点依赖。
- **证据回读**：目标或背包真变了才记 `dug <原方块>` / `craft ok +N`，不凭「按过左键」或「点击没报错」报成功；失败保留 `blocked` / `unconfirmed` 诊断。

## 设计边界

纯按需：不挂 `agent/pre-step`、不做热尾块、不常驻推状态、不碰会话日志与 surface。prompt cache 只受模型自己发起的工具调用影响。不另起 bot、不扩工具集、不凭空生成物品。

本地直连：只配 `endpoint`（默认 `http://127.0.0.1:29116`）、`timeoutMs`（默认 3000）、`enabled`。MC 与 DSH 同机时不需要跨机或防火墙。

## 安装（两步）

1. **装 mod**：把 `mc-mod/mc-starlight-bridge-0.1.0.jar` 放进 **客户端和服务端两边** `<MC 1.16.5 Forge 实例>/mods/`（服务端也要装，合成走服务端 `SimpleChannel`）。以她本人的账号登录客户端，mod 默认 host 模式，启动即监听 `127.0.0.1:29116`。mod 按 1.16.5 的 MCP/SRG 映射、`PlayerController` 挖掘入口、容器点击与 `WorkbenchContainer` 编译，换版本不能直接拿 jar 通用，需要按目标版本重新编译。详细见 [`mc-mod/README.md`](mc-mod/README.md)。
2. **装 DSH 插件**：

```bash
dsh plugin --profile <profile名> add github:bailuo14/dsh-mc-host
```

然后重启 DSH。插件自带 `cordis.patch.yml`（`dsh.bundle.patch`），无需手改 profile 补丁文件；本地调试可用 `dsh plugin --profile <profile名> add link:<本目录>`。

### 给模型的前置说明

模型在 DSH 会话里只能读到五个工具的 `description`，**不会读本 README**。因此 mod 名称、版本锁（1.16.5 / Forge 36.2.x / Java 8）、host 模式与本地端口已写进 `mc_state` 描述的开头，模型调用工具前就能看到；改端口只需改插件配置 `endpoint`，不用改工具描述。

## 免责与致谢

**借鉴与免责**：本实现借鉴了 [dsh-mc-agent](https://github.com/blueziii/dsh-mc-agent)（MIT，原项目 whale-craft）踩坑档案 #12/#24/#79/#4953 的合成判据（对账清格、光标放回、关窗刷新、回读背包才算成功），以及 `equipFor` 自动选工具的思路；代码为 host 模式 MC 客户端 mod 的独立 Java 重写，未复制 Mineflayer 或其源码，原项目版权与 MIT 许可归其作者所有。

## 测试

根目录 `npm test` — 协议层（真实本地 HTTP stub）+ 加载层（真 `defineTool` 注册与五工具 execute）。
`mc-mod/` 下 `./gradlew build` — 用 JDK 8 重编 mod（产物 `build/libs/mc-starlight-bridge-0.1.0.jar`）。
