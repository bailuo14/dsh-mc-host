package com.starlight.bridge;

import com.google.gson.*;
import com.mojang.authlib.GameProfile;
import com.sun.net.httpserver.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.GameSettings;
import net.minecraft.client.entity.player.ClientPlayerEntity;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.ServerPlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.inventory.container.ClickType;
import net.minecraft.inventory.container.Container;
import net.minecraft.inventory.container.WorkbenchContainer;
import net.minecraft.inventory.container.Slot;
import net.minecraft.server.MinecraftServer;
import net.minecraft.network.PacketBuffer;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.text.StringTextComponent;
import net.minecraft.world.World;
import net.minecraft.world.server.ServerWorld;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.common.util.FakePlayer;
import net.minecraftforge.common.util.FakePlayerFactory;
import net.minecraftforge.client.event.sound.PlaySoundEvent;
import net.minecraftforge.event.ServerChatEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.living.LivingHurtEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.network.NetworkEvent;
import net.minecraftforge.fml.network.NetworkRegistry;
import net.minecraftforge.fml.network.simple.SimpleChannel;
import net.minecraftforge.fml.event.server.FMLServerStartingEvent;
import net.minecraftforge.fml.event.server.FMLServerStoppingEvent;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

/**
 * Starlight Bridge v0.3 — 双实例版（操控已登录的星夜本人）。
 *
 * 两种模式（由系统属性 -Dstarlight.mode=host|fake 选择，默认 host）：
 *   host：目标 = 已登录的本地玩家 Xingye（服务器房主）；动作走客户端 KeyBinding
 *         模拟真按键，MC 原生移动/碰撞/跳跃，皮肤/背包/血量/饱食度都是她自己的。
 *   fake：目标 = FakePlayer（v0.2 单实例路线），服务端 setPos 推进；保留给一人一机对外发布。
 *
 * 极小协议不变：
 *   GET  /state          一行短码（坐标|朝向|脚下|前方|昼夜|hp|food|背包|附近）
 *   POST /act            w2 a1 space up2 mine3，按 tick 执行
 *   POST /say            说话（host 模式走玩家自身的聊天，fake 模式带 [星夜] 前缀）
 *   GET  /events         相关短事件，取走即清
 *   GET  /state?full=1   v0.1 完整 JSON，仅调试
 */
@Mod("mcstarlight")
public class StarlightBridgeMod {
    private static final int PORT = 29116;
    private static final int TICKS_PER_SEC = 20;
    private static final int MAX_SEQ_SECONDS = 10;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Pattern TOKEN = Pattern.compile("([a-zA-Z]+(?:\\+[a-zA-Z]+)*)(\\d*)");
    private static final String STARLIGHT_NAME = "Xingye";

    private final boolean hostMode = !"fake".equalsIgnoreCase(System.getProperty("starlight.mode", "host"));

    private HttpServer httpServer;
    private ExecutorService httpExecutor;
    private MinecraftServer server;
    private FakePlayer starlightFake;

    private final Queue<Step> stepQueue = new ConcurrentLinkedQueue<>();
    private final Queue<String> eventLog = new ConcurrentLinkedQueue<>();
    private Step currentStep = null;
    private int remainingTicks = 0;
    private boolean seqPendingReceipt = false;
    private String seqStartPos = "";
    private String seqStartAhead = "";
    private String seqStartBag = "";
    private boolean seqHasMine = false;
    private boolean seqHasMove = false;
    private int dugVerifyTicks = 0;
    private String dugPending = "";
    private String dugStartAhead = "";
    private String dugStartBag = "";
    private int lastHp = -1;

    /** 音效事件：借 zork2 的思路，用声音诊断受伤原因/找怪，同名 1 秒节流。 */
    private static final Pattern SOUND_KEEP = Pattern.compile(
        ".*(hurt|drown|fire|creeper|primed|explode|fall|splash|pickup|break|place|levelup|death|(^|\\.)eat(\\.|$)|drink).*");
    private final Map<String, Long> soundSeen = new ConcurrentHashMap<>();
    private volatile String lastHurtSound = "";
    private volatile long lastHurtSoundAt = 0;

    /** 本地意图 aim：按眼高到方块中心算 yaw/pitch，平滑转到位（借 dsh-mc-agent 的视线判据）。 */
    private int aimTicks = 0;
    private BlockPos aimTarget = null;
    private String aimName = null;
    private String aimWant = "log";

    /** 服务端权威合成通道：绕开客户端窗口同步与焦点依赖。 */
    private static final String PROTOCOL = "1";
    private SimpleChannel channel;

    /** 水中脱困本地意图：out，扫描最近干地后按 space+w 游过去。 */
    private int escapeTicks = 0;
    private BlockPos escapeTarget = null;

    /** 真截图：HTTP 线程置 pending，渲染线程在 ClientTickEvent 读帧缓冲并缩成小 PNG。 */
    private volatile boolean lookPending = false;
    private volatile int lookWidth = 192;
    private volatile String lookBase64 = null;

    private volatile boolean movingForward = false;
    private volatile boolean movingBack = false;
    private volatile boolean movingLeft = false;
    private volatile boolean movingRight = false;
    private volatile boolean jumping = false;
    private volatile boolean sneaking = false;
    private volatile boolean sprinting = false;
    private volatile boolean following = false;

    public StarlightBridgeMod() {
        MinecraftForge.EVENT_BUS.register(this);
        setupChannel();
        System.out.println("[StarlightBridge] Mod constructed (v0.25 " + (hostMode ? "host" : "fake") + " mode).");
    }

    private static class CraftMsg {
        final String what;
        CraftMsg(String what) { this.what = what; }
    }
    private void setupChannel() {
        channel = NetworkRegistry.newSimpleChannel(
            new ResourceLocation("mcstarlight", "bridge"),
            () -> PROTOCOL, PROTOCOL::equals, PROTOCOL::equals);
        channel.registerMessage(0, CraftMsg.class,
            (m, buf) -> buf.writeUtf(m.what),
            buf -> new CraftMsg(buf.readUtf(256)),
            (m, sup) -> sup.get().enqueueWork(() -> {
                ServerPlayerEntity p = sup.get().getSender();
                if (p != null) doCraftServer(p, m.what);
            }));
    }

    // ---------- 生命周期 ----------

    @SubscribeEvent
    public void onServerStarting(FMLServerStartingEvent event) {
        this.server = event.getServer();
        startHttpServer();
        System.out.println("[StarlightBridge] HTTP server started on port " + PORT);
    }

    @SubscribeEvent
    public void onServerStopping(FMLServerStoppingEvent event) {
        if (httpServer != null) httpServer.stop(0);
        if (httpExecutor != null) httpExecutor.shutdownNow();
        starlightFake = null;
    }

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (!hostMode) return;
        if (event.phase != TickEvent.Phase.START) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null || mc.level == null) return;
        GameSettings opt = mc.options;
        if (opt == null) return;

        // 纯文本诊断：HP 变化直接记事件，不等服务端 LivingHurtEvent（host 客户端收不到）
        int hp = (int) Math.ceil(mc.player.getHealth());
        if (lastHp >= 0 && hp != lastHp) {
            String why = "";
            if (hp < lastHp && System.currentTimeMillis() - lastHurtSoundAt < 1500 && !lastHurtSound.isEmpty()) {
                why = " " + lastHurtSound;
            }
            logEvent((hp < lastHp ? "hurt " : "heal ") + hp + why);
        }
        lastHp = hp;

        if (!focusLockApplied) {
            focusLockApplied = true;
            try {
                if (opt.pauseOnLostFocus) {
                    opt.pauseOnLostFocus = false;
                    opt.save();
                    logEvent("focus-lock");
                }
            } catch (Exception ignored) {}
        }
        if (currentStep != null || !stepQueue.isEmpty() || escapeTicks > 0 || aimTicks > 0 || lookPending) {
            ensureResumed(mc);
        }

        if (dugVerifyTicks > 0 && --dugVerifyTicks == 0) {
            String ahead = aheadBlock();
            String bag = bagLine();
            if (!ahead.equals(dugStartAhead) || !bag.equals(dugStartBag)) {
                logEvent("dug " + dugPending);
            }
            dugPending = "";
        }

        if (lookPending) {
            lookBase64 = captureLook(mc, lookWidth);
            lookPending = false;
        }

        if (escapeTicks > 0) {
            tickEscape(mc.player, opt);
            return;
        }
        if (aimTicks > 0) {
            tickAim(mc.player);
            return;
        }

        if (currentStep == null) {
            currentStep = stepQueue.poll();
            if (currentStep != null) {
                applyStep(currentStep);
                remainingTicks = currentStep.ticks;
            }
        }
        if (currentStep != null) {
            if (remainingTicks > 0) {
                // 客户端模拟真按键：MC 原生处理移动、碰撞、跳跃，不硬改坐标
                opt.keyUp.setDown(movingForward);
                opt.keyDown.setDown(movingBack);
                opt.keyLeft.setDown(movingLeft);
                opt.keyRight.setDown(movingRight);
                opt.keyJump.setDown(jumping);
                opt.keyShift.setDown(sneaking);
                opt.keySprint.setDown(sprinting);
                opt.keyUse.setDown(using);
                opt.keyAttack.setDown(mining);
                // 不走 KeyBinding.consumeClick / isMouseGrabbed 这两道前台门控，
                // 直接用公开 PlayerController API + 准星射线推进挖掘/交互，后台照样生效
                if (mining) driveMining(mc);
                if (using) driveUse(mc);
                applyClientTurn();
                remainingTicks--;
            }
            if (remainingTicks <= 0) {
                releaseKeys(opt);
                if (mc.gameMode != null) mc.gameMode.stopDestroyBlock();
                clearMovement();
                currentStep = null;
                if (stepQueue.isEmpty() && seqPendingReceipt) {
                    seqPendingReceipt = false;
                    String now = shortPos();
                    String ahead = aheadBlock();
                    String bag = bagLine();
                    StringBuilder ev = new StringBuilder("done ").append(now).append(' ').append(ahead);
                    // blocked 只对「含移动键却没挪窝」有意义；纯 mine/use/aim 不该靠坐标判 blocked
                    if (seqHasMove && now.equals(seqStartPos)) ev.append(" blocked");
                    // 证据回读（借 dsh-mc-agent「报成功要有证据」）：目标或背包真变了才记 dug。
                    // 服务端方块更新常晚一拍，未检出时留 10 tick 延迟复查，不谎报也不漏报
                    if (seqHasMine) {
                        if (!ahead.equals(seqStartAhead) || !bag.equals(seqStartBag)) {
                            ev.append(" dug ").append(seqStartAhead);
                        } else {
                            dugVerifyTicks = 10;
                            dugPending = seqStartAhead;
                            dugStartAhead = seqStartAhead;
                            dugStartBag = seqStartBag;
                        }
                    }
                    logEvent(ev.toString());
                }
            }
        }
    }

    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent event) {
        if (hostMode) return; // host 模式由客户端 tick 驱动
        if (event.phase != TickEvent.Phase.END || server == null) return;
        ServerWorld world = server.overworld();
        if (world == null) return;

        if (starlightFake == null) {
            GameProfile profile = new GameProfile(UUID.nameUUIDFromBytes("starlight-xingye".getBytes()), STARLIGHT_NAME);
            starlightFake = FakePlayerFactory.get(world, profile);
            BlockPos spawn = world.getSharedSpawnPos();
            starlightFake.setPos(spawn.getX() + 2, spawn.getY(), spawn.getZ());
            logEvent("in");
        }

        if (currentStep == null) {
            currentStep = stepQueue.poll();
            if (currentStep != null) {
                applyStep(currentStep);
                remainingTicks = currentStep.ticks;
            }
        }
        if (currentStep != null) {
            if (remainingTicks > 0) {
                applyFakeMovement();
                remainingTicks--;
            }
            if (remainingTicks <= 0) {
                clearMovement();
                currentStep = null;
                if (stepQueue.isEmpty() && seqPendingReceipt) {
                    seqPendingReceipt = false;
                    String now = shortPos();
                    logEvent("done " + now + " " + aheadBlock()
                        + (seqHasMove && now.equals(seqStartPos) ? " blocked" : ""));
                }
            }
        }
        if (following) doFollow(world);
    }

    @SubscribeEvent
    public void onChat(ServerChatEvent event) {
        String text = event.getMessage();
        if (text.length() > 60) text = text.substring(0, 60);
        logEvent("chat " + event.getUsername() + ":" + text);
    }

    @SubscribeEvent
    public void onPlaySound(PlaySoundEvent event) {
        String name = event.getName();
        if (name == null) return;
        String shortName = name.replace("minecraft:", "");
        if (!SOUND_KEEP.matcher(shortName).matches()) return;
        long now = System.currentTimeMillis();
        Long prev = soundSeen.get(shortName);
        if (prev != null && now - prev < 1000) return;
        soundSeen.put(shortName, now);
        if (shortName.contains("hurt") || shortName.contains("drown") || shortName.contains("fire")
            || shortName.contains("explode") || shortName.contains("fall")) {
            lastHurtSound = shortName;
            lastHurtSoundAt = now;
        }
        logEvent("sound " + shortName);
    }

    @SubscribeEvent
    public void onHurt(LivingHurtEvent event) {
        if (event.getEntityLiving() instanceof PlayerEntity) {
            PlayerEntity p = (PlayerEntity) event.getEntityLiving();
            if (isStarlight(p)) logEvent("hurt " + (int) p.getHealth());
        }
    }

    @SubscribeEvent
    public void onDeath(PlayerEvent.PlayerRespawnEvent event) {
        if (isStarlight(event.getPlayer())) logEvent("respawn");
    }

    // ---------- HTTP Server ----------

    private void startHttpServer() {
        try {
            httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", PORT), 0);
            httpServer.createContext("/state", this::handleState);
            httpServer.createContext("/act", this::handleAct);
            httpServer.createContext("/say", this::handleSay);
            httpServer.createContext("/events", this::handleEvents);
            httpServer.createContext("/look", this::handleLook);
            httpServer.createContext("/action", this::handleActionOld);
            httpExecutor = Executors.newFixedThreadPool(2);
            httpServer.setExecutor(httpExecutor);
            httpServer.start();
        } catch (IOException e) {
            System.err.println("[StarlightBridge] HTTP server failed: " + e.getMessage());
            e.printStackTrace();
        }
    }

    private void handleState(HttpExchange ex) throws IOException {
        if (!"GET".equals(ex.getRequestMethod())) { send(ex, 405, "err"); return; }
        try {
            if (ex.getRequestURI().toString().contains("full=1")) {
                send(ex, 200, buildStateJson());
            } else {
                send(ex, 200, buildStateLine());
            }
        } catch (Exception e) {
            send(ex, 500, "err " + escape(e.getMessage()));
        }
    }

    private void handleAct(HttpExchange ex) throws IOException {
        if (!"POST".equals(ex.getRequestMethod())) { send(ex, 405, "err"); return; }
        try {
            String raw = readBody(ex).trim();
            String seq = raw;
            if (raw.startsWith("{")) {
                JsonObject body = new JsonParser().parse(raw).getAsJsonObject();
                seq = body.has("seq") ? body.get("seq").getAsString() : "";
            }
            // 动作到来即自动恢复暂停菜单，不依赖窗口前台，不需要人守着
            Minecraft mc = Minecraft.getInstance();
            if (mc != null) mc.execute(() -> ensureResumed(mc));
            String cmd = seq.toLowerCase().trim();
            if (cmd.equals("out")) {
                if (startEscape()) { send(ex, 200, "ok out"); return; }
                send(ex, 200, "ok dry"); return;
            }
            if (cmd.equals("aim") || cmd.startsWith("aim ")) {
                final String want = cmd.length() > 3 ? cmd.substring(4).trim() : "log";
                if (startAim(want)) { send(ex, 200, "ok aim " + want); return; }
                send(ex, 200, "ok no-" + want); return;
            }
            if (cmd.startsWith("hold ")) {
                if (mc == null) { send(ex, 503, "err no client"); return; }
                final String item = cmd.substring(5).trim();
                mc.execute(() -> doHold(mc, item));
                send(ex, 200, "ok hold " + item);
                return;
            }
            if (cmd.startsWith("scan ")) {
                if (mc == null) { send(ex, 503, "err no client"); return; }
                final String target = cmd.substring(5).trim();
                mc.execute(() -> doScan(target));
                send(ex, 200, "ok scan " + target);
                return;
            }
            if (cmd.startsWith("craft")) {
                if (mc == null) { send(ex, 503, "err no client"); return; }
                final String what = cmd.length() > 5 ? cmd.substring(5).trim() : "";
                mc.execute(() -> doCraft(mc, what));
                send(ex, 200, "ok craft " + what);
                return;
            }
            if (cmd.equals("tool") || cmd.startsWith("slot")) {
                if (mc == null) { send(ex, 503, "err no client"); return; }
                final int slot = cmd.startsWith("slot") ? Integer.parseInt(cmd.substring(4)) - 1 : -1;
                mc.execute(() -> {
                    if (slot >= 0) {
                        if (mc.player != null && mc.player.inventory != null
                            && slot >= 0 && slot < mc.player.inventory.getContainerSize()) {
                            mc.player.inventory.selected = slot;
                            logEvent("slot " + (slot + 1));
                        } else logEvent("slot bad");
                    } else equipTool(mc);
                });
                send(ex, 200, "ok " + cmd);
                return;
            }
            List<Step> steps = parseSequence(seq);
            if (steps.isEmpty()) { send(ex, 400, "err seq"); return; }
            // 时间预算（借 digMsFor「到点松手 = 进度清零」）：mine 少于 3 秒先给提示，不谎报
            int totalSec = 0;
            boolean hasMine = false;
            boolean hasMove = false;
            for (Step s : steps) {
                totalSec += s.ticks / TICKS_PER_SEC;
                for (String k : s.keys) {
                    if (k.equals("mine")) hasMine = true;
                    if (k.equals("w") || k.equals("s") || k.equals("a") || k.equals("d")
                        || k.equals("space") || k.equals("shift") || k.equals("r") || k.equals("f")) hasMove = true;
                }
            }
            stepQueue.addAll(steps);
            if (!seqPendingReceipt) {
                seqStartPos = shortPos();
                seqStartAhead = aheadBlock();
                seqStartBag = bagLine();
                seqHasMine = hasMine;
                seqHasMove = hasMove;
            }
            seqPendingReceipt = true;
            send(ex, 200, "ok " + steps.size() + (hasMine && totalSec < 3 ? " short-dig" : ""));
        } catch (Exception e) {
            send(ex, 500, "err " + escape(e.getMessage()));
        }
    }

    private void handleSay(HttpExchange ex) throws IOException {
        if (!"POST".equals(ex.getRequestMethod())) { send(ex, 405, "err"); return; }
        try {
            JsonObject body = new JsonParser().parse(readBody(ex)).getAsJsonObject();
            String text = body.has("text") ? body.get("text").getAsString() : "";
            if (text.isEmpty()) { send(ex, 400, "err text"); return; }
            final String msg = text;
            if (hostMode) {
                Minecraft mc = Minecraft.getInstance();
                if (mc == null || mc.player == null) { send(ex, 503, "err no client"); return; }
                mc.execute(() -> {
                    mc.player.chat(msg);
                    logEvent("said " + (msg.length() > 60 ? msg.substring(0, 60) : msg));
                });
            } else if (server != null) {
                server.execute(() -> {
                    for (ServerPlayerEntity p : server.getPlayerList().getPlayers()) {
                        p.sendMessage(new StringTextComponent("§d[星夜] §r" + msg), UUID.randomUUID());
                    }
                    logEvent("said " + (msg.length() > 60 ? msg.substring(0, 60) : msg));
                });
            }
            send(ex, 200, "ok");
        } catch (Exception e) {
            send(ex, 500, "err " + escape(e.getMessage()));
        }
    }

    /** 请求真截图：返回 base64 PNG（小图，默认宽 192）。 */
    private void handleLook(HttpExchange ex) throws IOException {
        if (!"GET".equals(ex.getRequestMethod())) { send(ex, 405, "err"); return; }
        try {
            String uri = ex.getRequestURI().toString();
            int w = 192;
            if (uri.contains("w=")) {
                try { w = Integer.parseInt(uri.substring(uri.indexOf("w=") + 2).split("&")[0]); } catch (Exception ignored) {}
            }
            w = Math.max(64, Math.min(480, w));
            lookWidth = w;
            lookBase64 = null;
            lookPending = true;
            for (int i = 0; i < 40 && lookBase64 == null; i++) {
                try { Thread.sleep(50); } catch (InterruptedException ignored) { break; }
            }
            if (lookBase64 == null) { send(ex, 503, "err no frame"); return; }
            send(ex, 200, lookBase64);
        } catch (Exception e) {
            send(ex, 500, "err " + escape(e.getMessage()));
        }
    }

    /** 在渲染线程读主帧缓冲，翻转并缩到小图，PNG base64。 */
    private static String captureLook(Minecraft mc, int targetW) {
        try {
            net.minecraft.client.shader.Framebuffer fb = mc.getMainRenderTarget();
            if (fb == null) return null;
            int w = fb.width, h = fb.height;
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocateDirect(w * h * 4);
            fb.bindRead();
            org.lwjgl.opengl.GL11.glReadPixels(0, 0, w, h, org.lwjgl.opengl.GL11.GL_RGBA,
                org.lwjgl.opengl.GL11.GL_UNSIGNED_BYTE, buf);
            fb.unbindRead();
            buf.rewind();
            java.awt.image.BufferedImage src = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
            int[] pixels = new int[w * h];
            buf.rewind();
            for (int y = 0; y < h; y++) {
                int sy = h - 1 - y;
                for (int x = 0; x < w; x++) {
                    int r = buf.get() & 0xFF, g = buf.get() & 0xFF, b = buf.get() & 0xFF;
                    buf.get();
                    pixels[sy * w + x] = (r << 16) | (g << 8) | b;
                }
            }
            src.setRGB(0, 0, w, h, pixels, 0, w);
            int targetH = Math.max(36, Math.round(targetW * 9.0f / 16.0f));
            java.awt.image.BufferedImage small = new java.awt.image.BufferedImage(targetW, targetH, java.awt.image.BufferedImage.TYPE_INT_RGB);
            java.awt.Graphics2D g2 = small.createGraphics();
            g2.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g2.drawImage(src, 0, 0, targetW, targetH, null);
            g2.dispose();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            javax.imageio.ImageIO.write(small, "png", out);
            return Base64.getEncoder().encodeToString(out.toByteArray());
        } catch (Exception e) {
            System.err.println("[StarlightBridge] captureLook failed: " + e.getMessage());
            return null;
        }
    }

    private void handleEvents(HttpExchange ex) throws IOException {
        if (!"GET".equals(ex.getRequestMethod())) { send(ex, 405, "err"); return; }
        StringBuilder sb = new StringBuilder();
        String e;
        while ((e = eventLog.poll()) != null) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(e);
        }
        send(ex, 200, sb.length() == 0 ? "idle" : sb.toString());
    }

    @SuppressWarnings("unused")
    private void handleActionOld(HttpExchange ex) throws IOException {
        send(ex, 410, "use /act");
    }

    // ---------- 目标玩家 ----------

    /** host 模式取客户端本人；fake 模式取 FakePlayer。 */
    private PlayerEntity self() {
        if (hostMode) {
            Minecraft mc = Minecraft.getInstance();
            return (mc != null) ? mc.player : null;
        }
        return starlightFake;
    }

    private boolean isStarlight(PlayerEntity p) {
        return p != null && STARLIGHT_NAME.equals(p.getName().getString());
    }

    /** 服务端对应实体（host 模式下用于读背包等服务端权威数据；读不到则用客户端实体）。 */
    private PlayerEntity serverSelf() {
        if (server == null) return null;
        return server.getPlayerList().getPlayerByName(STARLIGHT_NAME);
    }

    // ---------- 动作解析与释放 ----------

    /** 通用字母转译：w/s/a/d/space/shift/r/use/mine/left/right/up/down 可直接 + 组合，如 "w+space3" 同时按住。 */
    private static List<Step> parseSequence(String seq) {
        List<Step> out = new ArrayList<>();
        if (seq == null) return out;
        Matcher m = TOKEN.matcher(seq.toLowerCase());
        int totalSec = 0;
        while (m.find()) {
            String[] keys = m.group(1).split("\\+");
            String num = m.group(2);
            int sec = num.isEmpty() ? 1 : Integer.parseInt(num);
            sec = Math.max(1, Math.min(sec, MAX_SEQ_SECONDS));
            totalSec += sec;
            if (totalSec > MAX_SEQ_SECONDS * 3) break;
            boolean ok = keys.length > 0;
            for (String k : keys) if (!isKnownKey(k)) ok = false;
            if (ok) out.add(new Step(keys, sec * TICKS_PER_SEC));
        }
        return out;
    }

    private static boolean isKnownKey(String key) {
        return key.equals("w") || key.equals("s") || key.equals("a") || key.equals("d")
            || key.equals("space") || key.equals("shift") || key.equals("r")
            || key.equals("f") || key.equals("x")
            || key.equals("left") || key.equals("right") || key.equals("up") || key.equals("down")
            || key.equals("use") || key.equals("mine");
    }

    private void applyStep(Step s) {
        for (String key : s.keys) {
            switch (key) {
                case "w":     movingForward = true; break;
                case "s":     movingBack = true; break;
                case "a":     movingLeft = true; break;
                case "d":     movingRight = true; break;
                case "space": jumping = true; break;
                case "shift": sneaking = true; break;
                case "r":     sprinting = true; break;
                case "left":  turnLeft = true; break;
                case "right": turnRight = true; break;
                case "up":    lookUp = true; break;
                case "down":  lookDown = true; break;
                case "use":   using = true; break;
                case "mine":  mining = true; break;
                case "f":     following = true; logEvent("follow"); break;
                case "x":
                    following = false;
                    clearMovement();
                    logEvent("idle " + shortPos());
                    break;
                default: break;
            }
        }
    }

    private volatile boolean turnLeft = false;
    private volatile boolean turnRight = false;
    private volatile boolean lookUp = false;
    private volatile boolean lookDown = false;
    private volatile boolean using = false;
    private volatile boolean mining = false;

    private void releaseKeys(GameSettings opt) {
        if (opt == null) return;
        opt.keyUp.setDown(false);
        opt.keyDown.setDown(false);
        opt.keyLeft.setDown(false);
        opt.keyRight.setDown(false);
        opt.keyJump.setDown(false);
        opt.keyShift.setDown(false);
        opt.keySprint.setDown(false);
        opt.keyUse.setDown(false);
        opt.keyAttack.setDown(false);
    }

    /** 找最近干地：脚下实心、脚位与头顶都不是水/岩浆，半径 8 内按水平距离最短。 */
    private BlockPos findDryLand(PlayerEntity s) {
        if (s == null) return null;
        int px = (int) Math.floor(s.getX()), py = (int) Math.floor(s.getY()), pz = (int) Math.floor(s.getZ());
        BlockPos best = null;
        int bestD2 = 999;
        for (int dx = -8; dx <= 8; dx++) {
            for (int dz = -8; dz <= 8; dz++) {
                int d2 = dx * dx + dz * dz;
                if (d2 == 0 || d2 >= bestD2) continue;
                for (int dy = -2; dy <= 2; dy++) {
                    String under = blockAt(new BlockPos(px + dx, py + dy - 1, pz + dz));
                    String feet = blockAt(new BlockPos(px + dx, py + dy, pz + dz));
                    String head = blockAt(new BlockPos(px + dx, py + dy + 1, pz + dz));
                    if (under.equals("water") || under.equals("lava") || under.equals("air")) continue;
                    if (feet.equals("water") || feet.equals("lava") || feet.equals("air") || feet.equals("cave_air")) continue;
                    if (head.equals("water") || head.equals("lava") || !head.equals("air")) continue;
                    bestD2 = d2;
                    best = new BlockPos(px + dx, py + dy, pz + dz);
                    break;
                }
            }
        }
        return best;
    }

    /** 找最近匹配方块（水平半径 10、上下 [-4,+6]），与 scan 同源；aim 按坐标锁它。 */
    private BlockPos nearestBlock(PlayerEntity s, String want) {
        return nearestBlock(s, want, 99999.0);
    }

    /** maxReach = 眼高到方块中心的最大 3D 距离；aim 只选 reach 内可达的目标，不再盲选最近的再报 far。 */
    private BlockPos nearestBlock(PlayerEntity s, String want, double maxReach) {
        if (s == null) return null;
        int px = (int) Math.floor(s.getX()), py = (int) Math.floor(s.getY()), pz = (int) Math.floor(s.getZ());
        net.minecraft.util.math.vector.Vector3d eye = s.getEyePosition(1.0f);
        BlockPos best = null;
        int bestD = 99999;
        for (int dx = -10; dx <= 10; dx++) {
            for (int dz = -10; dz <= 10; dz++) {
                int h2 = dx * dx + dz * dz;
                if (h2 > 100) continue;
                for (int dy = -4; dy <= 6; dy++) {
                    BlockPos p = new BlockPos(px + dx, py + dy, pz + dz);
                    if (!matchScan(blockAt(p), want)) continue;
                    double d3 = Math.hypot(Math.hypot(p.getX() + 0.5 - eye.x, p.getY() + 0.5 - eye.y),
                        p.getZ() + 0.5 - eye.z);
                    if (d3 > maxReach) continue;
                    int d = h2 + dy * dy;
                    if (d < bestD) { bestD = d; best = p; }
                    break;
                }
            }
        }
        return best;
    }

    private boolean startAim(String want) {
        PlayerEntity s = self();
        if (s == null) return false;
        BlockPos target = nearestBlock(s, want, 4.5);
        if (target == null) { logEvent("aim far " + want + " (no target in reach)"); return false; }
        aimTarget = target;
        aimName = blockAt(target);
        aimWant = want;
        aimTicks = 160; // 最多 8 秒
        logEvent("aim -> " + aimName + " " + target.getX() + "," + target.getY() + "," + target.getZ());
        return true;
    }

    /** 眼高→方块中心算 yaw/pitch，每 tick 转 ≤6°，到位即停；借 dsh-mc-agent 的 4.5 格 reach 判据。 */
    private void tickAim(PlayerEntity s) {
        if (s == null || aimTarget == null) { aimTicks = 0; return; }
        if (aimTicks-- <= 0) { aimTicks = 0; aimTarget = null; logEvent("aim lost"); return; }
        net.minecraft.util.math.vector.Vector3d eye = s.getEyePosition(1.0f);
        double dx = aimTarget.getX() + 0.5 - eye.x;
        double dy = aimTarget.getY() + 0.5 - eye.y;
        double dz = aimTarget.getZ() + 0.5 - eye.z;
        float wantYaw = (float) (Math.atan2(-dx, dz) * 57.29577951308232);
        float wantPitch = (float) (-Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)) * 57.29577951308232);
        // 归一化 yRot：Java % 对负数保留负号，累积转过约 360° 后 +540 兜不住，
        // dyaw 会算成几百度、clamp 成固定 ±6° 一直单向转，永远收不上目标
        s.yRot = ((s.yRot + 180f) % 360f + 360f) % 360f - 180f;
        float dyaw = ((wantYaw - s.yRot + 540f) % 360f) - 180f;
        float dpitch = wantPitch - s.xRot;
        s.yRot += Math.max(-6f, Math.min(6f, dyaw));
        s.xRot += Math.max(-6f, Math.min(6f, dpitch));
        if (aimTicks % 20 == 0) {
            logEvent("aim step yaw=" + fmt(s.yRot) + " want=" + fmt(wantYaw) + " d=" + fmt(dyaw));
        }
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if ((Math.abs(dyaw) < 1.5f && Math.abs(dpitch) < 1.5f) || dist > 4.5) {
            net.minecraft.util.math.BlockRayTraceResult hit = aheadHit();
            String msg;
            if (dist > 4.5) msg = "aim far " + aimName + " " + fmt(dist);
            else if (hit != null && matchScan(blockAt(hit.getBlockPos()), aimWant))
                msg = "aim " + aimWant + " hit " + relCoords(s, hit.getBlockPos());
            else msg = "aim " + aimWant + " blocked by " + aheadBlock();
            aimTicks = 0;
            aimTarget = null;
            logEvent(msg);
        }
    }

    private boolean startEscape() {
        PlayerEntity s = self();
        if (s == null) return false;
        String u = underBlock();
        if (!u.equals("water") && !u.equals("lava")) return false;
        BlockPos dry = findDryLand(s);
        if (dry == null) { logEvent("out no dry land"); return false; }
        stepQueue.clear();
        currentStep = null;
        seqPendingReceipt = false;
        escapeTarget = dry;
        escapeTicks = 240; // 最多 12 秒
        logEvent("out -> " + dry.getX() + "," + dry.getY() + "," + dry.getZ());
        return true;
    }

    /** 把任意物品从全背包换到手上（工作台、火把、木板等），不限工具。 */
    private void doHold(Minecraft mc, String item) {
        PlayerEntity s = self();
        if (mc.player == null || s == null || s.inventory == null) return;
        int size = s.inventory.getContainerSize();
        for (int i = 0; i < size; i++) {
            ItemStack st = s.inventory.getItem(i);
            if (st.isEmpty() || st.getItem().getRegistryName() == null) continue;
            String path = st.getItem().getRegistryName().getPath();
            if (path.equals(item) || (item.equals("plank") && path.endsWith("_planks"))) {
                equipSwap(s, i, path, "hand");
                return;
            }
        }
        logEvent("hold no-" + item);
    }

    /** 按方块名导出相对坐标（借 zork2「导出数据坐标」，不靠截图猜位置）。 */
    private void doScan(String target) {
        PlayerEntity s = self();
        if (s == null) { logEvent("scan no-player"); return; }
        int px = (int) Math.floor(s.getX()), py = (int) Math.floor(s.getY()), pz = (int) Math.floor(s.getZ());
        String want = target.toLowerCase();
        List<String> hits = new ArrayList<>();
        List<Integer> d2s = new ArrayList<>();
        for (int dx = -10; dx <= 10; dx++) {
            for (int dz = -10; dz <= 10; dz++) {
                int h2 = dx * dx + dz * dz;
                if (h2 > 100) continue;
                for (int dy = -4; dy <= 6; dy++) {
                    String b = blockAt(new BlockPos(px + dx, py + dy, pz + dz));
                    if (!matchScan(b, want)) continue;
                    hits.add(b + " " + dx + "," + dy + "," + dz);
                    d2s.add(h2 + dy * dy);
                    break;
                }
            }
        }
        Integer[] order = new Integer[hits.size()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, Comparator.comparingInt(i -> d2s.get(i)));
        StringBuilder out = new StringBuilder();
        for (int k = 0; k < Math.min(5, order.length); k++) {
            if (out.length() > 0) out.append(" | ");
            out.append(hits.get(order[k]));
        }
        logEvent("scan " + target + " -> " + (out.length() == 0 ? "none" : out));
    }

    private boolean matchScan(String block, String want) {
        if (block.equals(want)) return true;
        if (want.equals("log")) return block.endsWith("_log");
        if (want.equals("ore")) return block.endsWith("_ore");
        if (want.equals("plank")) return block.endsWith("_planks");
        if (want.equals("cobble")) return block.contains("cobblestone");
        return false;
    }

    /** 合成判据参考 dsh-mc-agent（blueziii/dsh-mc-agent，MIT 许可）踩坑档案 #12/#24/#79/#4953：
     *  动手前对账清格、取结果到光标再放回背包、收尾清格并关窗刷新、回读背包才算成功。
     *  走 handleInventoryMouseClick 真合成，服务端执行并扣真材料，不凭空塞物品。
     *  2×2 用背包容器，3×3 需先打开工作台。 */
    /** 客户端只发一个包，合成在服务端权威容器上同步执行（无窗口同步/焦点依赖）。 */
    private void doCraft(Minecraft mc, String what) {
        if (channel == null) { logEvent("craft no-channel"); return; }
        channel.sendToServer(new CraftMsg(what));
    }

    /** 服务端权威合成：直接调 container.clicked()，同一 tick 内顺序完成，服务端同步背包给客户端。 */
    private void doCraftServer(ServerPlayerEntity player, String what) {
        PlayerEntity s = player;
        Map<Integer, String> recipe;
        boolean bench;
        switch (what) {
            case "planks":
                bench = false; recipe = new LinkedHashMap<>();
                recipe.put(0, "log"); // 1 原木 → 4 木板，2×2 背包直合
                break;
            case "crafting_table":
                bench = false; recipe = new LinkedHashMap<>();
                recipe.put(0, "plank"); recipe.put(1, "plank"); recipe.put(2, "plank"); recipe.put(3, "plank");
                break;
            case "stick":
                bench = false; recipe = new LinkedHashMap<>();
                recipe.put(0, "plank"); recipe.put(2, "plank");
                break;
            case "wooden_pickaxe":
                bench = true; recipe = new LinkedHashMap<>();
                recipe.put(0, "plank"); recipe.put(1, "plank"); recipe.put(2, "plank");
                recipe.put(4, "stick"); recipe.put(7, "stick");
                break;
            case "stone_pickaxe":
                bench = true; recipe = new LinkedHashMap<>();
                recipe.put(0, "cobblestone"); recipe.put(1, "cobblestone"); recipe.put(2, "cobblestone");
                recipe.put(4, "stick"); recipe.put(7, "stick");
                break;
            default:
                logEvent("craft unknown " + what); return;
        }
        Container c = player.containerMenu;
        boolean openedTemp = false;
        if (bench && !(c instanceof WorkbenchContainer)) {
            // 服务端临时开 3×3 工作台容器（材料照扣、不凭空出物），绕开放置被拒/找不到桌子
            final BlockPos pos = player.blockPosition();
            player.openMenu(new net.minecraft.inventory.container.SimpleNamedContainerProvider(
                (id, inv, p) -> new WorkbenchContainer(id, inv,
                    net.minecraft.util.IWorldPosCallable.create(player.level, pos)),
                new StringTextComponent("Starlight Workbench")));
            c = player.containerMenu;
            openedTemp = true;
        }
        int inputCount = bench ? 9 : 4;
        int inputBase = 1;
        int before = countInBag(s, what);
        // 服务端容器是权威真值，同一 tick 内连续点击无回包时序问题
        for (int i = 0; i < inputCount; i++) {
            if (!c.getSlot(inputBase + i).getItem().isEmpty())
                c.clicked(inputBase + i, 0, ClickType.QUICK_MOVE, player);
        }
        for (Map.Entry<Integer, String> e : recipe.entrySet()) {
            int src = findCraftSlot(c, inputBase + inputCount, e.getValue());
            if (src < 0) { logEvent("craft lack " + e.getValue() + " for " + what); return; }
            c.clicked(src, 0, ClickType.PICKUP, player);
            c.clicked(inputBase + e.getKey(), 1, ClickType.PICKUP, player);
            c.clicked(src, 0, ClickType.PICKUP, player);
        }
        c.clicked(0, 0, ClickType.PICKUP, player);
        int empty = -1;
        if (!player.inventory.getCarried().isEmpty()) {
            empty = findEmptyBagSlot(c, inputBase + inputCount);
            if (empty >= 0) c.clicked(empty, 0, ClickType.PICKUP, player);
            // 兜底：没找到空槽/点击没放下时，直接 add 进背包，不把产物留在光标上
            if (!player.inventory.getCarried().isEmpty()) {
                ItemStack toAdd = player.inventory.getCarried().copy();
                player.inventory.add(toAdd);
                player.inventory.setCarried(toAdd);
            }
        }
        for (int i = 0; i < inputCount; i++) {
            if (!c.getSlot(inputBase + i).getItem().isEmpty())
                c.clicked(inputBase + i, 0, ClickType.QUICK_MOVE, player);
        }
        if (openedTemp) player.closeContainer();
        c.broadcastChanges();
        int made = countInBag(s, what) - before;
        String carried = player.inventory.getCarried().isEmpty() ? "-"
            : player.inventory.getCarried().getItem().getRegistryName().getPath();
        logEvent("craft " + what + (made > 0 ? " ok +" + made
            : " unconfirmed empty=" + empty + " carried=" + carried));
    }

    private int countInBag(PlayerEntity s, String name) {
        if (s == null || s.inventory == null) return 0;
        int n = 0;
        for (int i = 0; i < s.inventory.getContainerSize(); i++) {
            ItemStack st = s.inventory.getItem(i);
            if (st.isEmpty() || st.getItem().getRegistryName() == null) continue;
            if (craftMatch(st.getItem().getRegistryName().getPath(), name)) n += st.getCount();
        }
        return n;
    }

    private int findEmptyBagSlot(Container c, int minIndex) {
        for (Slot slot : c.slots) {
            if (slot.index >= minIndex && slot.getItem().isEmpty()) return slot.index;
        }
        return -1;
    }

    /** 对账后清空输入格；光标上若还留着东西，放回背包空槽（判据 #79）。 */
    private void clearCraftGrid(Minecraft mc, Container c, int cid, int base, int count) {
        for (int round = 0; round < 2; round++) {
            boolean any = false;
            for (int i = 0; i < count; i++) {
                if (!c.getSlot(base + i).getItem().isEmpty()) {
                    any = true;
                    mc.gameMode.handleInventoryMouseClick(cid, base + i, 0, ClickType.QUICK_MOVE, mc.player);
                }
            }
            if (!any) break;
        }
        if (!mc.player.inventory.getCarried().isEmpty()) {
            int empty = findEmptyBagSlot(c, base + count);
            if (empty >= 0) mc.gameMode.handleInventoryMouseClick(cid, empty, 0, ClickType.PICKUP, mc.player);
        }
    }

    private boolean craftMatch(String path, String want) {
        if (want.equals("plank") || want.equals("planks")) return path.endsWith("_planks");
        if (want.equals("log")) return path.endsWith("_log");
        return path.equals(want);
    }

    private int findCraftSlot(Container c, int minIndex, String want) {
        for (Slot slot : c.slots) {
            if (slot.index < minIndex) continue;
            ItemStack st = slot.getItem();
            if (st.isEmpty() || st.getItem().getRegistryName() == null) continue;
            if (craftMatch(st.getItem().getRegistryName().getPath(), want)) return slot.index;
        }
        return -1;
    }

    /** 借 dsh-mc-agent 的 equipFor：按准星方块在快捷栏挑趁手工具，不用截图看手里拿什么。 */
    private void equipTool(Minecraft mc) {
        PlayerEntity s = self();
        if (mc.player == null || s == null || s.inventory == null) return;
        net.minecraft.util.math.BlockRayTraceResult hit = aheadHit();
        if (hit == null) { logEvent("tool no-target"); return; }
        String name = blockAt(hit.getBlockPos());
        String kind = null;
        if (name.endsWith("_log") || name.equals("log") || name.endsWith("_wood")
            || name.endsWith("_planks") || name.contains("chest")) kind = "axe";
        else if (name.endsWith("_ore") || name.contains("stone") || name.endsWith("cobblestone")
            || name.endsWith("bricks") || name.contains("diorite") || name.contains("granite")
            || name.contains("andesite")) kind = "pickaxe";
        else if (name.endsWith("dirt") || name.endsWith("grass_block") || name.endsWith("sand")
            || name.endsWith("gravel") || name.endsWith("clay")) kind = "shovel";
        if (kind == null) { logEvent("tool none " + name); return; }
        // 扫全背包 0..35（工具常在主背包而非快捷栏），找到后换到当前选中槽
        int size = s.inventory.getContainerSize();
        String fallback = null;
        int fallbackSlot = -1;
        for (int i = 0; i < size; i++) {
            net.minecraft.item.ItemStack st = s.inventory.getItem(i);
            if (st.isEmpty() || st.getItem().getRegistryName() == null) continue;
            String path = st.getItem().getRegistryName().getPath();
            if (path.endsWith("_" + kind) || path.equals(kind)) {
                equipSwap(s, i, path, name);
                return;
            }
            if (fallbackSlot < 0 && (path.endsWith("_pickaxe") || path.endsWith("_axe")
                || path.endsWith("_shovel") || path.endsWith("_sword"))) {
                fallback = path; fallbackSlot = i;
            }
        }
        if (fallbackSlot >= 0) { equipSwap(s, fallbackSlot, fallback + "~", name); return; }
        logEvent("tool no-" + kind + " for " + name);
    }

    private void equipSwap(PlayerEntity s, int from, String path, String target) {
        int to = s.inventory.selected;
        if (from == to) { logEvent("tool " + path + " already for " + target); return; }
        net.minecraft.item.ItemStack tmp = s.inventory.getItem(from);
        s.inventory.setItem(from, s.inventory.getItem(to));
        s.inventory.setItem(to, tmp);
        logEvent("tool " + path + " slot" + (to + 1) + " for " + target);
    }

    /** 公开 PlayerController API 直驱挖掘：只在 !isDestroying 时 startDestroyBlock 一次，
     *  之后每 tick 调 continueDestroyBlock 推进进度。
     *  1.16.5 的 startDestroyBlock 每次调用都会把 destroyProgress 清零，反复调会退化成点按。 */
    private void driveMining(Minecraft mc) {
        if (mc.gameMode == null || mc.player == null) return;
        net.minecraft.util.math.BlockRayTraceResult hit = aheadHit();
        if (hit == null) { mc.gameMode.stopDestroyBlock(); return; }
        if (!mc.gameMode.isDestroying()) {
            mc.gameMode.startDestroyBlock(hit.getBlockPos(), hit.getDirection());
        } else {
            mc.gameMode.continueDestroyBlock(hit.getBlockPos(), hit.getDirection());
        }
        mc.player.swing(net.minecraft.util.Hand.MAIN_HAND);
    }

    private int useCooldown = 0;

    /** 右键交互/放置，同样绕开前台门控，0.5 秒一次节流。 */
    private void driveUse(Minecraft mc) {
        if (useCooldown > 0) { useCooldown--; return; }
        if (mc.gameMode == null || mc.player == null) return;
        net.minecraft.util.math.BlockRayTraceResult hit = aheadHit();
        if (hit != null) mc.gameMode.useItemOn(mc.player, mc.level, net.minecraft.util.Hand.MAIN_HAND, hit);
        else mc.gameMode.useItem(mc.player, mc.level, net.minecraft.util.Hand.MAIN_HAND);
        mc.player.swing(net.minecraft.util.Hand.MAIN_HAND);
        useCooldown = 10;
    }

    /** 后台不被焦点/暂停菜单打断：mod 启动锁死 pauseOnLostFocus，动作到来自动关掉暂停菜单。 */
    private static boolean focusLockApplied = false;

    private void ensureResumed(Minecraft mc) {
        if (mc != null && mc.screen instanceof net.minecraft.client.gui.screen.IngameMenuScreen) {
            mc.setScreen(null);
            logEvent("resume");
        }
    }

    /** 每 tick 转向干地并按住 w+space 上浮前推，上岸即停。 */
    private void tickEscape(PlayerEntity s, GameSettings opt) {
        if (s == null || opt == null) { escapeTicks = 0; return; }
        String u = underBlock();
        if (!u.equals("water") && !u.equals("lava")) {
            releaseKeys(opt);
            escapeTicks = 0;
            escapeTarget = null;
            logEvent("out " + shortPos());
            return;
        }
        if (escapeTicks-- <= 0 || escapeTarget == null) {
            releaseKeys(opt);
            escapeTicks = 0;
            escapeTarget = null;
            logEvent("out failed " + shortPos());
            return;
        }
        double dx = escapeTarget.getX() + 0.5 - s.getX();
        double dz = escapeTarget.getZ() + 0.5 - s.getZ();
        float want = (float) (Math.atan2(-dx, dz) * 57.29577951308232);
        float diff = ((want - s.yRot + 540f) % 360f) - 180f;
        s.yRot += Math.max(-6f, Math.min(6f, diff));
        opt.keyUp.setDown(true);
        opt.keyJump.setDown(true);
    }

    private void applyClientTurn() {
        if (!turnLeft && !turnRight && !lookUp && !lookDown) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null) return;
        float yawDelta = (turnLeft ? -1.0f : 0f) + (turnRight ? 1.0f : 0f);
        float pitchDelta = (lookUp ? -1.0f : 0f) + (lookDown ? 1.0f : 0f);
        mc.player.yRot += yawDelta;
        if (pitchDelta != 0f) {
            mc.player.xRot = MathHelper.clamp(mc.player.xRot + pitchDelta, -89.0f, 89.0f);
        }
    }

    private void applyFakeMovement() {
        if (starlightFake == null) return;
        float speed = sprinting ? 0.25f : 0.12f;
        float rad = starlightFake.yRot * 0.017453292F;
        float dx = 0, dz = 0;
        if (movingForward) { dx -= MathHelper.sin(rad) * speed; dz += MathHelper.cos(rad) * speed; }
        if (movingBack)    { dx += MathHelper.sin(rad) * speed; dz -= MathHelper.cos(rad) * speed; }
        if (movingLeft)    { dx -= MathHelper.cos(rad) * speed; dz -= MathHelper.sin(rad) * speed; }
        if (movingRight)   { dx += MathHelper.cos(rad) * speed; dz += MathHelper.sin(rad) * speed; }
        starlightFake.setPos(starlightFake.getX() + dx, starlightFake.getY(), starlightFake.getZ() + dz);
        if (jumping && starlightFake.isOnGround()) starlightFake.jumpFromGround();
        starlightFake.setShiftKeyDown(sneaking);
        starlightFake.setSprinting(sprinting);
        float pitchDelta = (lookUp ? -1.0f : 0f) + (lookDown ? 1.0f : 0f);
        if (pitchDelta != 0f) {
            starlightFake.xRot = MathHelper.clamp(starlightFake.xRot + pitchDelta, -89.0f, 89.0f);
        }
    }

    private void clearMovement() {
        movingForward = movingBack = movingLeft = movingRight = false;
        jumping = sneaking = sprinting = turnLeft = turnRight = lookUp = lookDown = using = mining = false;
        if (!hostMode && starlightFake != null) {
            starlightFake.setShiftKeyDown(false);
            starlightFake.setSprinting(false);
        }
    }

    private void doFollow(ServerWorld world) {
        if (starlightFake == null) return;
        List<ServerPlayerEntity> players = server.getPlayerList().getPlayers();
        if (players.isEmpty()) return;
        ServerPlayerEntity host = players.get(0);
        double dx = host.getX() - starlightFake.getX();
        double dz = host.getZ() - starlightFake.getZ();
        double dist = Math.sqrt(dx * dx + dz * dz);
        if (dist > 3.0) {
            starlightFake.yRot = (float) (Math.atan2(-dx, dz) * 57.29577951308232);
            starlightFake.setPos(starlightFake.getX() + dx / dist * 0.1, starlightFake.getY(), starlightFake.getZ() + dz / dist * 0.1);
        }
    }

    // ---------- 状态输出：一行紧凑码 ----------

    private String shortPos() {
        PlayerEntity p = self();
        if (p == null) return "none";
        return (int) Math.floor(p.getX()) + "," + (int) Math.floor(p.getY()) + "," + (int) Math.floor(p.getZ());
    }

    private String blockAt(BlockPos p) {
        PlayerEntity s = self();
        if (s == null || p == null) return "?";
        net.minecraft.block.Block b = s.level.getBlockState(p).getBlock();
        net.minecraft.util.ResourceLocation name = b.getRegistryName();
        return name == null ? "?" : name.getPath();
    }

    private String underBlock() {
        PlayerEntity s = self();
        if (s == null) return "?";
        return blockAt(new BlockPos(s.getX(), s.getY() - 1, s.getZ()));
    }

    /** 准星射线命中的那一格（挖掘/交互共用，与 /state 的前方方块同源）。 */
    private net.minecraft.util.math.BlockRayTraceResult aheadHit() {
        PlayerEntity s = self();
        if (s == null) return null;
        net.minecraft.util.math.vector.Vector3d eye = s.getEyePosition(1.0f);
        net.minecraft.util.math.vector.Vector3d look = s.getLookAngle();
        net.minecraft.util.math.vector.Vector3d to = eye.add(look.scale(5.0));
        net.minecraft.util.math.BlockRayTraceResult hit = s.level.clip(
            new net.minecraft.util.math.RayTraceContext(eye, to,
                net.minecraft.util.math.RayTraceContext.BlockMode.OUTLINE,
                net.minecraft.util.math.RayTraceContext.FluidMode.NONE, s));
        if (hit == null || hit.getType() == net.minecraft.util.math.RayTraceResult.Type.MISS) return null;
        return hit;
    }

    /** 准星射线命中的方块 + 相对脚的高度，例 "stone+1"；这就是左键真会挖到的那一格。 */
    private String aheadBlock() {
        PlayerEntity s = self();
        if (s == null) return "?";
        net.minecraft.util.math.BlockRayTraceResult hit = aheadHit();
        if (hit == null) return "air";
        BlockPos p = hit.getBlockPos();
        int dy = p.getY() - (int) Math.floor(s.getY());
        return blockAt(p) + (dy == 0 ? "" : (dy > 0 ? "+" + dy : String.valueOf(dy)));
    }

    private String relCoords(PlayerEntity s, BlockPos p) {
        return (p.getX() - (int) Math.floor(s.getX())) + ","
            + (p.getY() - (int) Math.floor(s.getY())) + ","
            + (p.getZ() - (int) Math.floor(s.getZ()));
    }

    /** 准心射线完整读数：方块@相对坐标 命中面 距离（MC 原生 clip，直接读射线数据）。 */
    private String rayLine(PlayerEntity s) {
        if (s == null) return "ray -";
        net.minecraft.util.math.BlockRayTraceResult hit = aheadHit();
        if (hit == null) return "ray miss";
        double dist = hit.getLocation().distanceTo(s.getEyePosition(1.0f));
        return "ray " + blockAt(hit.getBlockPos()) + "@" + relCoords(s, hit.getBlockPos())
            + " " + hit.getDirection().getName() + " " + (Math.round(dist * 10) / 10.0);
    }

    /** 背包：同名合并，最多 12 种，例 "oak_log×4,cooked_beef×2"。 */
    private String bagLine() {
        PlayerEntity authoritative = hostMode ? serverSelf() : self();
        PlayerEntity p = (authoritative != null) ? authoritative : self();
        if (p == null) return "-";
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (int i = 0; i < p.inventory.getContainerSize(); i++) {
            ItemStack st = p.inventory.getItem(i);
            if (st.isEmpty() || st.getItem().getRegistryName() == null) continue;
            String k = st.getItem().getRegistryName().getPath();
            counts.put(k, counts.getOrDefault(k, 0) + st.getCount());
        }
        if (counts.isEmpty()) return "-";
        List<String> parts = new ArrayList<>();
        int n = 0;
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            parts.add(e.getKey() + "x" + e.getValue());
            if (++n >= 12) break;
        }
        return String.join(",", parts);
    }

    private String nearLine() {
        PlayerEntity s = self();
        if (s == null) return "-";
        AxisAlignedBB box = new AxisAlignedBB(
            s.getX() - 12, s.getY() - 6, s.getZ() - 12,
            s.getX() + 12, s.getY() + 6, s.getZ() + 12);
        List<Entity> nearby = s.level.getEntities(s, box, e -> true);
        List<double[]> items = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (Entity e : nearby) {
            if (e == s) continue;
            String nm = null;
            if (e instanceof PlayerEntity) nm = e.getName().getString();
            else if (e.getType().getRegistryName() != null) nm = e.getType().getRegistryName().getPath();
            if (nm == null) continue;
            double dx = e.getX() - s.getX(), dy = e.getY() - s.getY(), dz = e.getZ() - s.getZ();
            names.add(nm);
            items.add(new double[] { dx * dx + dz * dz, dx, dy, dz });
        }
        if (names.isEmpty()) return "-";
        Integer[] order = new Integer[items.size()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, Comparator.comparingDouble(i -> items.get(i)[0]));
        double rad = s.yRot * 0.017453292F;
        StringBuilder out = new StringBuilder();
        for (int k = 0; k < Math.min(5, order.length); k++) {
            int i = order[k];
            double d2 = items.get(i)[0], dx = items.get(i)[1], dy = items.get(i)[2], dz = items.get(i)[3];
            double d = Math.sqrt(d2);
            double fwd = dx * -MathHelper.sin((float) rad) + dz * MathHelper.cos((float) rad);
            double right = dx * MathHelper.cos((float) rad) + dz * MathHelper.sin((float) rad);
            int h = (int) Math.round(dy);
            String dyTag = h >= 1 ? "+" + h : (h <= -1 ? String.valueOf(h) : "");
            if (out.length() > 0) out.append(',');
            out.append(names.get(i)).append('@').append(dirTag(fwd, right, d))
               .append((int) Math.round(d)).append(dyTag);
        }
        return out.toString();
    }

    /** 把相对位移投影成「左/右/前/后」短码（按距离比例，近距离也有方向）。 */
    private String dirTag(double fwd, double right, double dist) {
        double th = Math.max(0.8, dist * 0.45);
        String fb = fwd > th ? "前" : (fwd < -th ? "后" : "");
        String lr = right > th ? "右" : (right < -th ? "左" : "");
        return lr + fb;
    }

    /** 四向通行扫描（取代截图找路）：前/后/左/右各扫 3 格，报 flat / step / wall / gap。 */
    private String dirsLine(PlayerEntity s) {
        if (s == null) return "-";
        int px = (int) Math.floor(s.getX()), py = (int) Math.floor(s.getY()), pz = (int) Math.floor(s.getZ());
        double rad = s.yRot * 0.017453292F;
        double fx = -MathHelper.sin((float) rad), fz = MathHelper.cos((float) rad);
        double rx = MathHelper.cos((float) rad), rz = MathHelper.sin((float) rad);
        double[][] dirs = { { fx, fz }, { -fx, -fz }, { -rx, -rz }, { rx, rz } };
        String[] labels = { "前", "后", "左", "右" };
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            String tag = "flat";
            for (int k = 1; k <= 3; k++) {
                int x = px + (int) Math.round(dirs[i][0] * k);
                int z = pz + (int) Math.round(dirs[i][1] * k);
                String feet = blockAt(new BlockPos(x, py, z));
                String under = blockAt(new BlockPos(x, py - 1, z));
                String above = blockAt(new BlockPos(x, py + 1, z));
                if (!feet.equals("air") && !feet.equals("cave_air") && !feet.equals("water")) {
                    tag = above.equals("air") || above.equals("cave_air") ? "step" : "wall";
                    break;
                }
                if (under.equals("air") || under.equals("cave_air") || under.equals("water") || under.equals("lava")) {
                    tag = "gap";
                    break;
                }
            }
            if (out.length() > 0) out.append(' ');
            out.append(labels[i]).append(':').append(tag);
        }
        return out.toString();
    }

    /** 最近掉落物的方向/距离（不用截图就知道往哪走捡东西）。 */
    private String dropHint(PlayerEntity s) {
        if (s == null || s.level == null) return "-";
        AxisAlignedBB box = new AxisAlignedBB(
            s.getX() - 8, s.getY() - 5, s.getZ() - 8,
            s.getX() + 8, s.getY() + 8, s.getZ() + 8);
        List<net.minecraft.entity.item.ItemEntity> drops =
            s.level.getEntitiesOfClass(net.minecraft.entity.item.ItemEntity.class, box);
        double best = 99, bx = 0, bz = 0;
        for (net.minecraft.entity.item.ItemEntity e : drops) {
            double d = Math.hypot(e.getX() - s.getX(), e.getZ() - s.getZ());
            if (d < best) { best = d; bx = e.getX() - s.getX(); bz = e.getZ() - s.getZ(); }
        }
        if (best > 8) return "-";
        double rad = s.yRot * 0.017453292F;
        double fwd = bx * -MathHelper.sin((float) rad) + bz * MathHelper.cos((float) rad);
        double right = bx * MathHelper.cos((float) rad) + bz * MathHelper.sin((float) rad);
        return "item@" + dirTag(fwd, right, best) + (int) Math.round(best);
    }

    /** 感知翻译：地形类别 + 最近原木的方向和距离，压成一句短码（借鉴 dsh-mc-agent 的 brief 纪律）。 */
    private String senseLine() {
        PlayerEntity s = self();
        if (s == null) return "none|-";
        int px = (int) Math.floor(s.getX()), py = (int) Math.floor(s.getY()), pz = (int) Math.floor(s.getZ());
        String terrain = "flat";
        int water = 0, hazard = 0, gap = 0;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                for (int dy = -2; dy <= 0; dy++) {
                    String b = blockAt(new BlockPos(px + dx, py + dy, pz + dz));
                    if (b.equals("water")) water++;
                    else if (b.equals("lava") || b.equals("fire") || b.equals("cactus") || b.equals("magma_block")) hazard++;
                    else if (dy == 0 && b.equals("air")) gap++;
                }
            }
        }
        if (hazard > 0) terrain = "hazard";
        else if (water >= 6) terrain = "water";
        else if (gap >= 3) terrain = "gap";

        // 头顶空间：从脚 +1 往上数空几格，low=顶死/跳不起来（借鉴 mc_map{mode:"column"}）
        int head = 0;
        for (int dy = 1; dy <= 3; dy++) {
            String b = blockAt(new BlockPos(px, py + dy, pz));
            if (b.equals("air") || b.equals("cave_air") || b.equals("water")) head++;
            else break;
        }
        terrain += (head <= 1 ? "+low" : "+h" + head);
        if (s.isInWater()) terrain += "+wet";

        // 找最近的原木（水平半径 8、上下 [-3,+6]），报方向、距离和相对高度
        String bestName = null;
        int bestDist = 999, bx = 0, bz = 0, by = 0;
        for (int dx = -8; dx <= 8; dx++) {
            for (int dz = -8; dz <= 8; dz++) {
                int d2 = dx * dx + dz * dz;
                if (d2 >= bestDist * bestDist) continue;
                for (int dy = -3; dy <= 6; dy++) {
                    String b = blockAt(new BlockPos(px + dx, py + dy, pz + dz));
                    if (b.endsWith("_log") || b.equals("log")) {
                        bestDist = (int) Math.round(Math.sqrt(d2));
                        bestName = b; bx = dx; bz = dz; by = dy;
                        break;
                    }
                }
            }
        }
        String tree = "-";
        if (bestName != null) {
            double rad = s.yRot * 0.017453292F;
            double fwd = bx * -MathHelper.sin((float) rad) + bz * MathHelper.cos((float) rad);
            double right = bx * MathHelper.cos((float) rad) + bz * MathHelper.sin((float) rad);
            String dzTag = by > 0 ? "+" + by : (by < 0 ? String.valueOf(by) : "");
            tree = bestName + "@" + dirTag(fwd, right, bestDist) + bestDist + dzTag;
        }
        return terrain + "|" + tree;
    }

    private String heldLine() {
        PlayerEntity s = self();
        if (s == null || s.inventory == null) return "held:-";
        net.minecraft.item.ItemStack st = s.inventory.getItem(s.inventory.selected);
        if (st.isEmpty() || st.getItem().getRegistryName() == null) return "held:none";
        return "held:" + st.getItem().getRegistryName().getPath();
    }

    /** 坐标|朝向|脚下|前方|昼夜|hp|food|背包|附近|地形|原木|四向|掉落|手持|射线 */
    private String buildStateLine() {
        PlayerEntity s = self();
        if (s == null) return "wait";
        PlayerEntity authoritative = hostMode ? serverSelf() : s;
        PlayerEntity stat = (authoritative != null) ? authoritative : s;
        long t = s.level.getDayTime() % 24000;
        return shortPos() + '|'
            + Math.round(s.yRot) + '|'
            + underBlock() + '|'
            + aheadBlock() + '|'
            + ((t < 12300 || t > 23800) ? "day" : "night") + '|'
            + (int) Math.ceil(stat.getHealth()) + '|'
            + stat.getFoodData().getFoodLevel() + '|'
            + bagLine() + '|'
            + nearLine() + '|'
            + senseLine() + '|'
            + dirsLine(s) + '|'
            + dropHint(s) + '|'
            + heldLine() + '|'
            + rayLine(s);
    }

    /** 完整 JSON，仅 ?full=1 调试，不进模型上下文。 */
    private String buildStateJson() {
        PlayerEntity s = self();
        if (s == null) { return "{\"status\":\"not_ready\"}"; }
        PlayerEntity authoritative = hostMode ? serverSelf() : s;
        PlayerEntity stat = (authoritative != null) ? authoritative : s;
        JsonObject o = new JsonObject();
        o.addProperty("status", "online");
        o.addProperty("mode", hostMode ? "host" : "fake");
        o.addProperty("name", stat.getName().getString());
        o.addProperty("x", fmt(s.getX()));
        o.addProperty("y", fmt(s.getY()));
        o.addProperty("z", fmt(s.getZ()));
        o.addProperty("yaw", fmt(s.yRot));
        o.addProperty("health", fmt(stat.getHealth()));
        o.addProperty("hunger", stat.getFoodData().getFoodLevel());
        o.addProperty("bag", bagLine());
        o.addProperty("near", nearLine());
        return GSON.toJson(o);
    }

    // ---------- 工具 ----------

    private void logEvent(String e) {
        eventLog.offer(e);
        while (eventLog.size() > 30) eventLog.poll();
    }

    private static String readBody(HttpExchange ex) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int n;
        while ((n = ex.getRequestBody().read(chunk)) != -1) buf.write(chunk, 0, n);
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void send(HttpExchange ex, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
    }

    private static String escape(String s) {
        if (s == null) return "";
        return s.replace("\r", " ").replace("\n", " ");
    }

    private static float fmt(double v) { return Math.round(v * 100) / 100.0f; }

    private static class Step {
        final String[] keys;
        final int ticks;
        Step(String[] keys, int ticks) { this.keys = keys; this.ticks = ticks; }
    }
}
