/**
 * dsh-mc-host — 让 DSH 里的她操控 MC 里已登录的本人。
 *
 * 与 mc-starlight-bridge mod（v0.27 host 模式，服务端权威合成）配套，走本机 127.0.0.1:29116。
 * 极小协议，纯按需：
 *   mc_state   GET  /state   一行短码：坐标|朝向|脚下|前方|昼夜|hp|food|背包|附近|地形|原木|四向|掉落|手持|射线
 *   mc_act     POST /act     按键序列 + aim/tool/hold/scan/craft/out 本地意图
 *   mc_events  GET  /events  相关短事件（聊天/受伤原因/音效/坐标扫描/回执），取走即清
 *   mc_say     POST /say     以她本人的身份说话
 *   mc_look    GET  /look    按需第一人称小图（默认不读图）
 *
 * 红线：不挂 agent/pre-step、不做热尾块、不常驻推状态、不碰会话日志与 surface。
 *       prompt cache 只受模型自己发起的工具调用影响，绝不由插件主动改前缀。
 */

import { defineTool } from '@deepseek-ai/dsh-tools'
import Schema from '@deepseek-ai/schemastery'
import { callBridge } from './bridge.js'

export const name = 'mc-starlight-bridge'
export const inject = ['tools']

let attachments = null

export const Config = Schema.object({
  enabled: Schema.boolean().default(true),
  endpoint: Schema.string().default('http://127.0.0.1:29116'),
  timeoutMs: Schema.number().default(3000),
})

const textResult = value => [{ type: 'text', text: String(value) }]
const json = value => JSON.stringify(value)

export function apply(ctx, config = {}) {
  const cfg = {
    enabled: config.enabled !== false,
    endpoint: String(config.endpoint || 'http://127.0.0.1:29116'),
    timeoutMs: Math.max(500, Math.min(15000, Number(config.timeoutMs) || 3000)),
  }
  const call = (path, opts = {}) => callBridge(cfg.endpoint, path, { ...opts, timeoutMs: cfg.timeoutMs })
  const tool = (name, description, parameters, run) => defineTool({
    name, description, parameters,
    output: { schema: { type: 'string' }, render: (_args, value) => textResult(value) },
    async execute(args, _exec) {
      if (!cfg.enabled) return json({ error: '插件已停用' })
      try { return json(await run(args ?? {})) }
      catch (err) { return json({ error: String(err?.message ?? err) }) }
    },
  })

  ctx.tools.register(tool(
    'mc_state',
    '前置：配套 mc-starlight-bridge mod（版本锁 MC 1.16.5 + Forge 36.2.x + Java 8，host 模式，本机 127.0.0.1:29116），未装或版本不符时本组 mc_* 工具不可用。查询 MC 里她本人的当前状态：一行短码，依次为 坐标|朝向|脚下方块|准星命中方块(带相对高度如 stone+1)|昼夜|血量|饱食度|背包|附近实体|地形+头顶空间(flat+h3/low，+wet 表示人在水里、挖掘慢 5 倍)|最近原木@方向距离+相对高度|四向通行(前/后/左/右各扫 3 格：flat 可平走/step 一格台阶可跳/wall 墙/gap 坑)|最近掉落物@方向距离|手持物品|准心射线(方块@相对坐标 命中面 距离)。纯文本几何感知，不需要截图就能判断往哪走、往哪跳、去哪捡；water/gap/hazard 先绕开，low 表示头顶顶死跳不起来。',
    {},
    async () => {
      const r = await call('/state')
      return r.ok ? { state: r.text } : { error: r.error }
    },
  ))

  ctx.tools.register(tool(
    'mc_act',
    '操控 MC 里她本人按键。seq 为字母序列，数字是秒数（默认 1 秒，最长 10 秒）：w/s/a/d 前后左右，space 跳/上浮，shift 潜行，r 疾跑，left/right 左右转视角，up/down 抬头/低头，use 右键交互，mine 左键挖掘/攻击，f 跟随玩家，x 停下。用 + 组合同时按住，如 "w+space3"（边游边前推）、"w+r2"。"hold <物品名>" 把任意物品从全背包换到手上（如 crafting_table/plank）；"scan <方块名>" 导出最近 5 处相对坐标 dx,dy,dz（支持 stone/cobble/log/ore/plank 等，结果走 mc_events）；"craft <name>" 是真合成（服务端权威、扣真材料）：crafting_table / stick 用背包 2×2 直合，wooden_pickaxe / stone_pickaxe 由服务端临时 3×3 工作台直合，无需在世界里放桌子；"tool" 是按准星方块自动换趁手工具（原木/木板→斧，石/矿→镐，土/沙→铲），"slot1"~"slot9" 直选快捷栏；"out" 是水中脱困意图：自动找最近干地并按 space+w 游上岸；"aim" 或 "aim <方块名>" 是瞄准意图：按坐标转到最近匹配方块中心（眼高≤4.5 格），到位后用准心射线验证，回 "aim <名> hit dx,dy,dz" 或 "blocked by <挡路方块>"，再配 mine 挖。挖草/树叶 mine3、挖原木/泥土 mine6、挖石头 mine8+（到点松手进度清零）；回执只有目标或背包真变了才记 "dug <原方块>"，不凭按键报成功。执行回执由 mc_events 取。',
    { seq: { type: 'string', description: '按键序列，如 w2 a1 space 或 mine2' } },
    async args => {
      const seq = String(args.seq ?? '').trim()
      if (!seq) return { error: 'seq 不能为空' }
      const r = await call('/act', { method: 'POST', body: seq })
      return r.ok ? { accepted: r.text } : { error: r.error }
    },
  ))

  ctx.tools.register(tool(
    'mc_events',
    '取走 MC 侧的相关短事件（别人对她说话、受伤原因 hurt <hp> <音效>、关键音效 sound <名> 用来找怪/诊断摔伤溺水烧伤、scan 坐标表、动作完成回执），取走即清；没有事件返回 idle。不回聊天栏刷屏。',
    {},
    async () => {
      const r = await call('/events')
      return r.ok ? { events: r.text } : { error: r.error }
    },
  ))

  ctx.tools.register(tool(
    'mc_say',
    '让 MC 里她本人以当前登录角色的身份在聊天栏说一句话。仅在想说话时调用，不要逐字刷屏。',
    { text: { type: 'string', description: '要说的话' } },
    async args => {
      const text = String(args.text ?? '').trim()
      if (!text) return { error: 'text 不能为空' }
      const r = await call('/say', { method: 'POST', body: JSON.stringify({ text }) })
      return r.ok ? { sent: r.text } : { error: r.error }
    },
  ))

  // 图像附件是后出现的能力服务，安全挂载，不裸调未声明 inject
  if (typeof ctx.inject === 'function') {
    ctx.inject(['attachments'], scoped => {
      attachments = scoped.get?.('attachments') ?? null
    })
  }

  ctx.tools.register(defineTool({
    name: 'mc_look',
    description: '👁 看一眼 MC 里她本人的第一人称真画面（小图内联）+ 三段式感知：① 我看到（图里数出来的）② 程序检测到（状态短码：坐标|朝向|脚下|准星命中|昼夜|血量|饱食度|背包|附近|地形+头顶空间|最近原木）③ 不确定（未加载区块、客户端预测，别把推测当事实）。默认只用 mc_state 一行短码 + mc_events 回执 + aim/dug 证据，不需要每步看图；只有纯文本判不准（认建筑/颜色/地形细节）时才按需调一次，一张图够连做几步。',
    parameters: {
      width: { type: 'number', description: '图宽，默认 192，64–480；越大越慢越费 token' },
    },
    output: {
      schema: { type: 'object', properties: {}, additionalProperties: true },
      render: (_args, value) => {
        const blocks = [{ type: 'text', text: String(value?.text ?? JSON.stringify(value)) }]
        if (value?.image?.attachment) blocks.push({ type: 'image', attachment: value.image.attachment })
        return blocks
      },
    },
    async execute(args, _exec) {
      if (!cfg.enabled) return json({ error: '插件已停用' })
      try {
        const w = Math.max(64, Math.min(480, Number(args?.width) || 192))
        const [pic, state] = await Promise.all([
          call('/look?w=' + w),
          call('/state'),
        ])
        if (!pic.ok) return json({ error: pic.error })
        if (!state.ok) return json({ error: state.error })
        const f = state.text.split('|')
        const detected = [
          '位置 ' + f[0] + '，朝向 ' + f[1] + '°',
          '脚下 ' + f[2] + '，准星命中 ' + f[3] + '（左键会挖这一格）',
          '昼夜 ' + f[4] + '，血量 ' + f[5] + '，饱食 ' + f[6],
          '背包 ' + f[7],
          '附近 ' + (f[8] || '-'),
          '地形与头顶 ' + (f[9] || '-') + '，最近原木 ' + (f[10] || '-'),
        ].join('；')
        const text = [
          '👁 第一人称 ' + w + '×' + Math.round(w * 9 / 16) + '（见图）：',
          '① 我看到：图里数出来的画面事实，准星压着什么、谁在哪一侧、手里拿什么。',
          '② 程序检测到：' + detected,
          '③ 不确定：未加载区块与客户端预测不可当事实；①② 对不上时以程序射线为准。',
        ].join('\n')
        const out = { text, state: state.text }
        if (attachments && typeof attachments.saveImage === 'function') {
          try {
            out.image = { attachment: await attachments.saveImage({
              data: new Uint8Array(Buffer.from(pic.text, 'base64')),
              mediaType: 'image/png',
              name: 'mc-look.png',
            }) }
          } catch (err) { out.imageError = String(err?.message ?? err) }
        } else {
          out.imageError = '宿主没有 attachments 服务'
        }
        return json(out)
      } catch (err) { return json({ error: String(err?.message ?? err) }) }
    },
  }))

  ctx.logger?.info?.('[mc-starlight-bridge] 已注册 5 工具 (host=' + cfg.endpoint + ')')
}
