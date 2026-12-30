# SaveSync 事件时机与 Mixin 实证（EVENT-TIMING）

> 版本：v1.0（2026-12-29，architect）。目标：MC 1.21.1 + NeoForge 21.1.268 + Java 21。
> 证据来源（本机实读）：
> - **MC 1.21.1 反编译源码**（NeoForm 产出，来自 `E:\JavaProjects\FirstMod\build\moddev\artifacts\neoforge-21.1.265-sources.jar`；21.1.268 仍是 MC 1.21.1，MC 类未变）。解压副本在 `%TEMP%\savesync-arch-src\`。
> - **NeoForge 21.1.265 与 21.1.268 sources jar**：`D:\gradle\gradle_cache\caches\modules-2\files-2.1\net.neoforged\neoforge\21.1.268\f45818f808341da675a857f7747de0cf89819b8a\neoforge-21.1.268-sources.jar`。逐文件对比：`ServerStoppedEvent`、`ServerLifecycleHooks`、`IConfigScreenFactory`、`RegisterClientCommandsEvent`、`GameShuttingDownEvent` 在 21.1.265 与 21.1.268 **字节相同**；21.1.268 sources jar 只含 NeoForge 类（不含 MC 反编译类），MC 类以 21.1.265 的 NeoForm 反编译为准。
> - **FML 4.0.45 loader jar** `javap`：`ModContainer.registerExtensionPoint`、`@Mod(dist=...)`。
> - **本机可用模板** `E:\JavaProjects\AeroChunk`（NeoForge 1.21.1 + ModDevGradle 2.0.148，已构建/可运行）：`neoforge.mods.toml` 的 `[[mixins]]`、`aerochunk.mixins.json`、mixin 类。
> - 标注：**【实证】**=源码/字节码/模板可查；**【需实机】**=必须在 `runClient` 或 PCL 实机验证。
> - 核对限制：`21.1.268` 的 MC 反编译源码尚未在本机产出（构建用 21.1.265 模板），但 21.1.268 是 1.21.1 的补丁版，`WorldOpenFlows.openWorld` 等 vanilla 方法签名在 1.21.1 内一致；首次 21.1.268 构建后可再 diff 一次。

---

## 0. 结论速览

| 需求 | 结论 | 级别 |
|---|---|---|
| 打开世界前自动 pull | **Mixin `@Inject` 到 `net.minecraft.client.gui.screens.worldselection.WorldOpenFlows#openWorld(String, Runnable)` 的 `@At("HEAD")`，`cancellable = true`**。这是 vanilla 自己创建 `LevelStorageAccess`/获取 `session.lock` 之前的最后安全点 | 【实证】签名/顺序；【需实机】注入生效与放行 |
| 能否只用 ScreenEvent 拦截 | **不能**做到自动、可靠的“开世界前”。`ScreenEvent.Opening` 没有“用户点了某个存档、即将 openWorld”的语义；不能替代 HEAD 拦截。ScreenEvent 只用于 UI 刷新/按钮 | 【实证】无对应事件；NeoForge 无 `WorldOpenEvent`（单机客户端） |
| 退出后自动 push | 监听 **`ServerStoppedEvent`**（`NeoForge.EVENT_BUS`，服务器线程同步派发）。此时 `MinecraftServer.stopServer()` 已完成：保存玩家/区块 → 关层级 → `storageSource.close()`（释放 `session.lock`）→ 才 post 事件 | 【实证】源码顺序 |
| `ServerStoppedEvent` 取世界路径 | `event.getServer().getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize()`（`ROOT = "."`）；或打开时保存的 `Minecraft.getInstance().getLevelSource().getLevelPath(worldName)`。**不要用 `IntegratedServer.getServerDirectory()`**（它返回 gameDir，不是存档目录） | 【实证】 |
| `session.lock` 判断 | vanilla 用 `net.minecraft.util.DirectoryLock`：锁文件 `<save>/session.lock`，`FileChannel.tryLock()` 独占；在 `LevelStorageAccess` 构造器里 `DirectoryLock.create(levelDir)` 获取，`storageSource.close()` 释放。core 用同法探测 `FileChannel.open(CREATE, WRITE)+tryLock()`；或 mod 可直接用 `DirectoryLock.isLocked(saveDir)` | 【实证】 |
| `ServerStoppingEvent` / `LevelEvent.Unload` / `ClientPlayerNetworkEvent.LoggingOut` / `GameShuttingDownEvent` | **都不能作为 push 时机**：发生在存档保存/锁释放之前 | 【实证】 |
| 退出客户端时等待 push | NeoForge 21.1.265/268 **没有 `ClientStoppingEvent`**。退出路径：`Main` 在 `minecraft.run()` 返回后调用 `minecraft.destroy()` → `disconnect()`（内部等 `integratedserver.isShutdown()`；期间触发 `ServerStoppedEvent`）→ `close()` → `System.exit(0)`。用 **JVM shutdown hook**（注册一次）在退出时 `awaitIdle(≤N 秒)`；或 Mixin `Minecraft.destroy()` TAIL。推荐 shutdown hook | 【实证】路径；【需实机】等待行为 |
| Mods 菜单 Config 入口 | `container.registerExtensionPoint(IConfigScreenFactory.class, (mc, parent) -> new ConfigurationScreen(container, parent))`，`ConfigurationScreen`/`IConfigScreenFactory` 在 21.1.1/21.1.268 可用 | 【实证】源码；【需实机】界面显示 |
| 命令 | 注册 **`RegisterClientCommandsEvent`**（`NeoForge.EVENT_BUS`，仅客户端；`getDispatcher(): CommandDispatcher<CommandSourceStack>`）。`/savesync …` 客户端命令；`/savesync` 在标题界面不可用（标题界面用自建 `SaveSyncScreen`） | 【实证】签名；【需实机】聊天执行 |
| Mixin 注册（1.21.1） | `neoforge.mods.toml` 顶层 `[[mixins]] config = "savesync.mixins.json"`；json：`required=true, package="dev.savesync.mixin", compatibilityLevel="JAVA_21", minVersion="0.8", client=["WorldOpenFlowsMixin"]`。**无需额外 Gradle 依赖/注解处理器/refmap**（AeroChunk 同线模板已如此工作） | 【实证】AeroChunk 模板 + 268 sources；【需实机】`client` 数组 |
| `ScreenEvent.Opening` 用于世界列表刷新 | 可选：退出世界回标题后 `SelectWorldScreen` 重建即可；不需要 ScreenEvent 刷新存档列表。若要在暂停菜单加按钮，用 `ScreenEvent.Init.Post` 在 `PauseScreen` 上 `addRenderableWidget`（可选增强）。**不依赖它做同步** | 【建议】 |

---

## 1. 打开世界前：`WorldOpenFlows.openWorld` 精确分析

### 1.1 源码事实（MC 1.21.1，NeoForm 反编译）

类：`net.minecraft.client.gui.screens.worldselection.WorldOpenFlows`（`@OnlyIn(Dist.CLIENT)`），字段 `Minecraft minecraft; LevelStorageSource levelSource;`。

```java
// 1.21.1 源码（WorldOpenFlows.java:257-263）
public void openWorld(String worldName, Runnable onFail) {
    this.minecraft.forceSetScreen(new GenericMessageScreen(Component.translatable("selectWorld.data_read")));
    LevelStorageSource.LevelStorageAccess levelstoragesource$levelstorageaccess = this.createWorldAccess(worldName);
    if (levelstoragesource$levelstorageaccess != null) {
        this.openWorldLoadLevelData(levelstoragesource$levelstorageaccess, onFail);
    }
}

// createWorldAccess → levelSource.validateAndCreateAccess(levelName)
// LevelStorageSource.java:347-354
public LevelStorageAccess validateAndCreateAccess(String saveName) throws IOException, ContentValidationException {
    Path path = this.getLevelPath(saveName);
    ...
    return new LevelStorageSource.LevelStorageAccess(saveName, path);
}

// LevelStorageSource.java:417-421：构造器里拿锁
LevelStorageAccess(String levelId, Path levelDir) throws IOException {
    ...
    this.lock = DirectoryLock.create(levelDir);   // ← <save>/session.lock 的 FileChannel.tryLock()，在此获得
}

// LevelStorageSource.java:646-649
public void close() throws IOException { this.lock.close(); }   // ← 停服时释放
```

`DirectoryLock.create`（`net.minecraft.util.DirectoryLock`，`LOCK_FILE = "session.lock"`）：`FileChannel.open(saveDir/session.lock, CREATE, WRITE)` → 写入 UTF-8 雪人字节（`☃`）→ `tryLock()`；拿不到抛 `LockException("already locked ...")`。`isLocked(Path levelDir)` 公开静态方法：以 `WRITE` 打开（不 CREATE）并 `tryLock()`，返回是否被占。

调用者（1.21.1）：`WorldSelectionList` 内 `WorldListEntry` 的加载逻辑：
```java
this.minecraft.createWorldOpenFlows().openWorld(this.summary.getLevelId(), () -> {
    this.minecraft.setScreen(this.screen);
    ...
    WorldSelectionList.this.reloadWorldList();
});
```
`worldName` 即存档目录名（`LevelSummary.getLevelId()`，支持中文“联机”）。`Minecraft.createWorldOpenFlows()` 每次 new 一个 `WorldOpenFlows`。其它入口（`createFreshLevel` 新建世界、`createLevelFromExistingSettings` 重开）不经过 `openWorld`，**新建世界无 `.git` 不需要同步**；本模组只拦截已有世界打开。

**结论**：`openWorld` 第一行 `forceSetScreen` 之后立刻 `createWorldAccess` 拿 `session.lock`。所以：
- **唯一安全的自动拉取拦截点 = `openWorld` 方法入口（HEAD）**，在任何 `LevelStorageAccess`/`session.lock` 创建之前。
- 不能拦 `doWorldLoad`、`openWorldLoadLevelData`、`openWorldLoadLevelStem`、`LevelStorageAccess.<init>`、`GenericMessageScreen` 显示之后——那时 `session.lock` 已被 vanilla 持有，且可能已读/写 `level.dat`。在这些点做 `reset --hard` 既危险又会被我们自己的锁探测拒绝。

### 1.2 为什么不用纯 NeoForge 事件（自动拉取）

- NeoForge 21.1.1 客户端没有“单机世界即将打开”的可取消事件；`ScreenEvent.Opening` 是 Screen 切换事件，`SelectWorldScreen` 打开时与具体世界无关；世界列表按钮点击在 `WorldSelectionList.WorldListEntry` 内部直接调 `openWorld`，没有事件钩子。`ScreenEvent.Opening` 对 `GenericMessageScreen` 触发时锁已获取，太晚。
- 因此自动拉取必须 Mixin（lead 已原则批准）。若某环境 Mixin 不可用，安全降级：**不拉取**、不拦截，玩家仍可正常进入；日志/聊天 WARN 提示手动同步（`autoPull` 不可用）。

### 1.3 Mixin 实现要点（可直接照写）

文件：`src/main/java/dev/savesync/mixin/WorldOpenFlowsMixin.java`（包 `dev.savesync.mixin`）

```java
package dev.savesync.mixin;

import net.minecraft.client.gui.screens.worldselection.WorldOpenFlows;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(WorldOpenFlows.class)
public abstract class WorldOpenFlowsMixin {
    /**
     * 在 vanilla 创建 LevelStorageAccess / 获取 session.lock 之前拦截。
     * 只有 SaveSyncOpenGate.tryIntercept 返回 true（已接管，异步同步中）时才 cancel；
     * 返回 false 时原方法原样执行（不受管/未启用/正在放行重入）。
     */
    @Inject(method = "openWorld(Ljava/lang/String;Ljava/lang/Runnable;)V", at = @At("HEAD"), cancellable = true)
    private void savesync$beforeOpenWorld(String worldName, Runnable onFail, CallbackInfo ci) {
        Object self = this;
        if (dev.savesync.client.SaveSyncOpenGate.tryIntercept((WorldOpenFlows) self, worldName, onFail)) {
            ci.cancel();
        }
    }
}
```

注意：
1. `tryIntercept` 必须在客户端主线程、**极快返回**（不联网/不哈希/不 sleep）；它把 `(self, worldName, onFail)` 交给 `SaveSyncOpenGate`，由后者 `minecraft.setScreen(同步/加载 Screen)` 并提交后台任务。
2. `SaveSyncOpenGate.tryIntercept(...)` 返回 `true` 表示“由我接管打开流程，原版这次不执行”；返回 `false` 表示原版照常打开（未受管存档、`enabled=false`、`autoPull=false`、或在放行重入中）。
3. **放行 = 带 bypass 标记重新调用原方法**（在主线程）：
   ```java
   // 在 SaveSyncOpenGate 中（主线程调用）
   bypassWorld.set(worldName);          // ThreadLocal<String> 或 AtomicReference
   try {
       self.openWorld(worldName, wrappedOnFail);
   } finally {
       bypassWorld.remove();
   }
   ```
   `tryIntercept` 开头：`if (worldName.equals(bypassWorld.get())) return false;` → 这次 Mixin 不 cancel，原版执行（此时锁尚未获取，正好由 vanilla 获取）。`wrappedOnFail` 内先 `service.setWorldActive(false)`（若 vanilla 在拿锁前失败会走 onFail），再调用原始 `onFail`；同时清理 `activeSaveDir`。
   - 用**同一个 `WorldOpenFlows self`** 重入（Mixin 里 `(WorldOpenFlows)(Object)this` 传给 gate），避免重新 new 的差异（两者等价，但同实例更稳）。
   - 若同步结果允许进入：在调用 `self.openWorld` **之前** `service.setWorldActive(true)` 并记录 `activeSaveDir = mc.getLevelSource().getLevelPath(worldName)`；`ServerStoppedEvent` 时再 `setWorldActive(false)`。
4. **重入保护**：`AtomicBoolean openFlowActive` 防止用户连点/多个打开流程；在最终放行、取消（`onFail.run()`）、错误界面关闭时清理。
5. **取消/出错返回存档列表**：在客户端主线程调用原始 `onFail.run()`（`WorldSelectionList` 的 onFail 是回到 `SelectWorldScreen` 并刷新列表），或 `minecraft.setScreen(screen)` 自建界面；不要吞掉 `onFail`。
6. **不能阻塞主线程**：不能在 Mixin/`startSync` 中同步等待。后台 executor → 完成后 `Minecraft.getInstance().execute(() -> { ... })` 回主线程切界面/放行。
7. 同步期间显示的 `Screen` 由模组自建（如 `SaveSyncLoadingScreen extends Screen`），显示“正在同步存档 联机…”并可显示阶段文字（`startSync` 可提供进度回调或仅静态提示）；不要用 `GenericMessageScreen`（它只是文本，无取消）。**必须在任何 vanilla 世界打开前保持此 Screen**。

### 1.4 打开前流程（状态图）

```text
用户点击存档（WorldSelectionList）
  → [主线程] openWorld(worldName, onFail) HEAD → tryIntercept
      ├─ 不受管/禁用/自动拉取关闭 → return false → vanilla 照常打开（不 pull，绝不修改）
      └─ 受管 + autoPull → ci.cancel()
           → [主线程] 显示 SaveSyncLoadingScreen；提交后台任务
           → [worker] service.setWorldActive(false)（此时应已 false）; startSync(SyncOptions.defaults())
                ├─ NO_OP / FAST_FORWARDED / AHEAD_PUSHED / KEPT_LOCAL / AHEAD_PENDING → 放行
                ├─ NEEDS_CONFIRM → [主线程] 显示 SaveSyncConfirmScreen(case, 选项)
                │      ├─ 用户选 FORCE_MERGE / OVERWRITE_LOCAL / KEEP_LOCAL → [worker] startSync(SyncOptions.of(choice)) 再判
                │      ├─ 用户取消 → onFail.run()（回存档列表）
                │      └─ 成功后 → 放行（KEEP_LOCAL 允许直接放行；warning 提示）
                ├─ DIVERGED_REFUSED / ERROR / REFUSED_* / BLOCKED_WORLD_OPEN → [主线程] 错误/提示界面
                │      ├─ 返回（默认）→ onFail.run()
                │      └─ 可选“仍要进入（不同步，不推荐）”→ 放行（仅 DIVERGED/ERROR 时提供；必须显式）
                └─ 其它 → 错误界面
           → [主线程] 放行：service.setWorldActive(true); activeSaveDir=...; bypass=worldName;
                       self.openWorld(worldName, wrappedOnFail); finally bypass=null
  → [vanilla] 获取 session.lock、加载世界、IntegratedServer 启动
```

> 注意：`KEEP_LOCAL` 只用于用户显式选择（或配置 `dirty.*=keep_local`）；`NEEDS_CONFIRM` 默认不自动放行。
> `onFail` 由 `WorldSelectionList` 提供；自建按钮“返回”调用 `mc.setScreen(new SelectWorldScreen(...))` 不必须，优先 `onFail.run()`。

### 1.5 `session.lock` 探测与 `worldActive` 的关系

- `startSync` 在打开前执行：此时 vanilla 尚未拿锁；`worldActive` 应 false（上一世界关闭时已复位）。若因为异常残留 true（例如上次打开失败未复位），core 会返回 `BLOCKED_WORLD_OPEN`，需在错误路径/`onFail` 复位。
- core 的锁探测（`FileChannel.open(session.lock, CREATE, WRITE) + tryLock()`）在打开前会成功并立刻释放；**注意探测会创建 0 字节/或替换原内容？** 实现只 open 不写入、不截断，不会改内容；Minecraft 下次 `DirectoryLock.create` 仍会写雪人字节并加锁。安全。
- 世界打开后：Minecraft 持有 `session.lock` 的 OS 独占锁 + `worldActive=true`。此时 `/savesync pull`（对当前存档）被 core 双重拒绝；其它进程也无法获取锁。

---

## 2. 退出世界后：`ServerStoppedEvent` 与锁释放

### 2.1 源码事实（MC 1.21.1）

`MinecraftServer.runServer()` 的 `finally`（约 741–760 行）：

```java
} finally {
    try {
        this.stopped = true;
        this.stopServer();
    } catch (Throwable t) {
        LOGGER.error("Exception stopping the server", t);
    } finally {
        if (this.services.profileCache() != null) { ... }
        net.neoforged.neoforge.server.ServerLifecycleHooks.handleServerStopped(this);  // ← 这里 post ServerStoppedEvent
        this.onServerExit();
    }
}
```

`MinecraftServer.stopServer()`（592–646 行）：`playerList.saveAll()` → **`saveAllChunks(false, true, false)`**（含 `storageSource.saveDataTag`）→ 每个 `ServerLevel`：`NeoForge.EVENT_BUS.post(LevelEvent.Unload)` + `serverLevel.close()` → `resources.close()` → **`this.storageSource.close()`**（`DirectoryLock.close()` 释放 `session.lock`）。

`runServer()` 循环结束前先 `ServerLifecycleHooks.handleServerStopping(this)`（post `ServerStoppingEvent`）→ 此时尚未 `stopServer`。

`isShutdown()`：`return !this.serverThread.isAlive();`（1125 行）→ **在 `ServerStoppedEvent` 派发时 server 线程仍存活，`isShutdown()==false`**。不要在事件处理器里等 `isShutdown()`（会自等）。`Minecraft.disconnect()` 的 `while (!integratedserver.isShutdown()) runTick(false)` 会一直跑到 server 线程退出，所以回到标题界面时锁必然已释放。

**结论**：`ServerStoppedEvent`（`net.neoforged.neoforge.event.server.ServerStoppedEvent`，父类 `ServerLifecycleEvent`，`getServer()` 返回 `MinecraftServer`）是清理完成、锁已释放后的第一个稳定回调。事件在 **服务器线程同步派发**，处理器应只做：复位 `worldActive`、记录存档路径、`executor.submit(autoPush)`；**不做 I/O、不阻塞**。

参考 `ServerLifecycleHooks.handleServerStopped`（21.1.268 与 265 字节相同）：先 `NeoForge.EVENT_BUS.post(new ServerStoppedEvent(server))`，然后 `currentServer=null`、`exitLatch.countDown()`、卸载 server configs。

### 2.2 世界路径获取（实证）

- 推荐（不依赖打开时上下文）：`event.getServer().getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize()`。
  - `MinecraftServer.getWorldPath(LevelResource)`（1954 行）→ `storageSource.getLevelPath(levelResource)`；`LevelResource.ROOT = new LevelResource(".")`；`LevelResource.LOCK_FILE = new LevelResource("session.lock")`。`getWorldPath(ROOT)` = `<save>/.` → normalize 得存档目录。`storageSource.close()` 只关锁，不清理 `levelDirectory`/`resources`，事件里仍可用。
  - 验证：`getWorldPath(LevelResource.LOCK_FILE)` 应等于 `<save>/session.lock`。
- 备选：打开时记录 `activeSaveDir = Minecraft.getInstance().getLevelSource().getLevelPath(worldName)`（`LevelStorageSource.getLevelPath(String)` = `baseDir.resolve(saveName)`）。`ServerStoppedEvent` 用它匹配当前存档；若不一致（异常）以 `getWorldPath(ROOT)` 为准并 WARN。
- **陷阱**：`IntegratedServer.getServerDirectory()` 覆写为 `this.minecraft.gameDirectory.toPath()`（第 155 行），是**游戏目录**不是存档目录，不能拿来拼 `session.lock`/做 Git 仓路径。`MinecraftServer.getServerDirectory()` 在专用服务器才是世界根。
- 专用服务器：`ServerStoppedEvent` 也会触发；`getWorldPath(ROOT)` 给出世界目录。本模组定位客户端单机，可将 `server.isDedicatedServer()` 时跳过（或按配置支持）。`ServerStoppedEvent` 也会在专用服务器停服时触发，若跳过则不影响单机。

### 2.3 退出 handler 代码草图

```java
// 在 mod 构造器或 @EventBusSubscriber(modid = SaveSyncMod.MOD_ID, bus = Bus.GAME) 中注册（客户端）
@SubscribeEvent
public static void onServerStopped(ServerStoppedEvent event) {
    MinecraftServer server = event.getServer();
    if (server.isDedicatedServer()) return;                  // MVP：仅单机
    Path saveDir = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
    SaveSyncRuntime.get().onIntegratedServerStopped(saveDir); // 只做内存操作 + executor.submit
}

// SaveSyncRuntime#onIntegratedServerStopped（在服务器线程执行，必须立刻返回）
void onIntegratedServerStopped(Path saveDir) {
    // 1) 找到该存档（受管才处理；用 activeSaveDir / 扫描缓存的规范化路径匹配）
    // 2) service.setWorldActive(false)（worldActive 只用于挡 pull；lock 释放已由 vanilla 完成，core 仍会探测）
    // 3) if (autoPush && service != null) worker.submit(() -> runAutoPush(service));
    // 4) 不 join、不 sleep、不读文件
}
```

`runAutoPush`（worker 线程）：`PushResult r = service.autoPush();` → 结果存 `lastResult`（线程安全）→ `Minecraft.getInstance().execute(() -> notifyChat(...))`（若游戏仍在运行；退出中则只写日志）。失败：聊天/日志提示“已保留本地提交，可 /savesync retry 或下次启动自动补推”，不重复提交/不 reset。

### 2.4 事件对比表（何时不能用）

| 事件/位置 | 触发时机 | 能否当 push 时机 |
|---|---|---|
| `ServerStoppingEvent` | 主循环退出前、`stopServer()` 之前 | ❌ 世界还在保存、锁还持有 |
| `LevelEvent.Unload`（每维度） | `stopServer()` 中途，逐维关闭 | ❌ 后续维度/全局数据未保存完、锁未释放 |
| `ClientPlayerNetworkEvent.LoggingOut` | `Minecraft.disconnect` 开头/连接关闭时 | ❌ 集成服务器仍在保存、锁仍持有 |
| `ServerStoppedEvent` | `stopServer()` 全部完成（含 `storageSource.close()`）之后 | ✅ **唯一推荐** |
| `GameShuttingDownEvent` | `Minecraft.stop()`（窗口关闭/退出菜单）、仍在世界时 | ❌ 仅可标记 exiting；不能 push；此时 `disconnect` 尚未发生 |
| `Minecraft.destroy()` TAIL / shutdown hook | 真正退出 JVM 前 | ✅ 用于“等待已提交的 autoPush 完成”（不用于启动 push） |
| `ClientTickEvent`/轮询 | 任意 tick | ❌ 锁未释放，不能作为 push 触发；最多用于 UI 轮询 |

补充：从暂停菜单“保存并退出到标题”也会走 `disconnect()` → `ServerStoppedEvent` → 异步 autoPush；玩家回到标题界面时 push 仍在后台进行，完成后聊天栏可能不在（标题无聊天）→ 用 toast/日志/下次进入时状态提示。下一次打开世界若 push 尚未完成，`startSync` 会做 fetch 并看到本地 AHEAD（若 push 未成功）或本地未提交脏（若 autoPush 还在跑）→ 用每存档锁 + `BUSY` 提示；此时应提示“上次同步仍在进行”而不是破坏性操作（startSync 拿不到锁返回 BUSY → 阻断打开，提示稍后重试；或等待 worker 完成）。设计建议：`SaveSyncOpenGate` 在 `startSync` 返回 `BUSY` 时显示“上一次同步仍在进行，请稍候”，提供“重试”按钮；不要放行。

---

## 3. 退出客户端时的等待（不挂起游戏，也不丢 push）

### 3.1 启动/退出调用链（实证）

- `net.minecraft.client.main.Main.main`：`minecraft.run();`（230 行）→ `minecraft.destroy();`（236 行）。
- `Minecraft.stop()`（1608 行）：`if (isRunning()) NeoForge.EVENT_BUS.post(new GameShuttingDownEvent()); this.running = false;`。
- `Minecraft.destroy()`（1078 行）：`if (level != null) level.disconnect(); this.disconnect();` → `disconnect(Screen, boolean)` 中 `while (!integratedserver.isShutdown()) runTick(false);`（等待服务器线程退出，期间 `ServerStoppedEvent` 已触发、autoPush 已提交 worker）；随后 `close()`；`finally { if (delayedCrash == null) System.exit(0); }`。
- 即：**窗口关闭 → ServerStoppedEvent（调度 autoPush）→ 返回标题/退出循环 → disconnect 完成 → close → System.exit(0)**。`System.exit(0)` 会触发 JVM shutdown hooks。

### 3.2 推荐：shutdown hook + 有界等待

在 mod 初始化时（一次）：
```java
Runtime.getRuntime().addShutdownHook(new Thread(() -> {
    SaveSyncRuntime.get().awaitIdleForExit(/*maxMillis*/ 20_000L);
}, "savesync-shutdown-wait"));
```
`awaitIdleForExit`：等待 `worker` 队列清空且无运行中任务（含 `autoPush`）最多 N 秒；N 到则 `service.close()`/`shutdownNow()`（中断 git 子进程；已创建的本地 commit 保留，下次 `pushPending` 补推）；**绝不超过 N 秒**。建议 N 可配置 `general.shutdownWaitSeconds=20`，过大让用户觉得“退游戏卡住”；20s 内的 push 若没完就下次补推（commit 已保留）。

注意：
- 只有**真正退出游戏**才等；从世界退回标题不等（后台跑，玩家可继续操作；再开世界时 `BUSY` 处理见 §2.4）。
- shutdown hook 不能依赖 Minecraft 类/主线程（它们可能已关闭）。`notifyChat` 在退出时用 `Minecraft.getInstance().isRunning()` 判断或只写日志。
- 若 `ServerStoppedEvent` 来不及调度 autoPush 就 `System.exit`（例如 `GameShuttingDownEvent` 后立刻强退/崩溃），hook 看到无任务直接返回；本地未提交改动仍在，下次退出/手动 push 处理。崩溃/强杀不跑 hook：本地文件仍在；下次启动状态机处理（无锁残留，OS 释放文件锁）。
- 备选：Mixin `@Inject(method="destroy", at=@At("TAIL"))` 在 `System.exit` 前等待；但 `destroy()` 的 `finally` 里 `System.exit(0)` 使 TAIL 是否执行取决于注入点（`@At("TAIL")` 在 finally 前？在 `System.exit` 前，实际 `System.exit` 在 finally 内，TAIL 位于 try/finally 结构之前… 风险高）。**优先 shutdown hook**（简单、不依赖 Mixin 顺序）。【需实机】验证 hook 等待期间 autoPush 能跑完，日志有 `[PUSH_DONE]` 或超时日志。

### 3.3 实机验证清单（退出）
1. 进入受管世界 → 修改存档 → “保存并退出到标题”：日志出现 `ServerStoppedEvent` handler → `autoPush` → commit/push 成功；`session.lock` 在 push 开始时已能独占（core 无 `SESSION_LOCK_HELD` 重试日志或仅极短重试）。
2. 同样操作后**直接关窗口**（退出游戏）：shutdown hook 等待，push 完成或超时后退出；下次启动 `git status` / `git log origin/main` 验证提交已在远端或本地待补推。
3. 世界打开时 `/savesync pull` → 返回 `BLOCKED_WORLD_OPEN`，存档未被修改（mtime/tree 不变）。
4. 用另一进程/脚本模拟 `session.lock` 被占（如 Java 小程序 tryLock）→ `autoPush` 返回 `SESSION_LOCK_HELD` 且不 commit/push；释放后重试成功。

---

## 4. 配置 GUI 与 Mods 菜单入口（实证）

### 4.1 可用 API（21.1.1 / 21.1.268 均存在）

- `net.neoforged.neoforge.client.gui.IConfigScreenFactory`（接口）：
  ```java
  public interface IConfigScreenFactory extends IExtensionPoint {
      Screen createScreen(ModContainer container, Screen modListScreen);
      static Optional<IConfigScreenFactory> getForMod(IModInfo selectedMod);
  }
  ```
- `net.neoforged.neoforge.client.gui.ConfigurationScreen`（`public final class ConfigurationScreen extends OptionsSubScreen`）：
  - 构造器：`public ConfigurationScreen(ModContainer mod, Screen parent)`（2 参，通用自动界面）；另有 3 参扩展构造器。
  - 类注释给出官方注册示例：
    ```java
    @Mod(value = "examplemod", dist = Dist.CLIENT)
    public class ExampleMod {
        public ExampleMod(ModContainer container) {
            container.registerExtensionPoint(IConfigScreenFactory.class, (mc, parent) -> new ConfigurationScreen(container, parent));
        }
    }
    ```
  - `addOptions()` 遍历 `ModConfig.Type.values()` 与 `ModConfigs.getConfigSet(type)`，为 `mod.getModId()` 的所有已加载配置显示分区（COMMON/CLIENT/SERVER 均可显示；未加载的配置按钮禁用）。本模组的 `COMMON` 配置会被显示；`ModConfigSpec.isLoaded()` 为 true 后可编辑并保存。
- `ModContainer`（FML loader 4.0.45，javap）：
  - `public <T extends IExtensionPoint> void registerExtensionPoint(Class<T>, T)`
  - `public <T extends IExtensionPoint> void registerExtensionPoint(Class<T>, Supplier<T>)`
  - `public void registerConfig(ModConfig.Type, IConfigSpec)` / `(ModConfig.Type, IConfigSpec, String fileName)`
- `@Mod` 接口（javap）：`String value(); Dist[] dist();` → 可写 `@Mod(value = SaveSyncMod.MOD_ID, dist = Dist.CLIENT)` 使模组仅客户端加载（避免专用服务器加载客户端 Screen/Mixin 类）。AeroChunk 用 `@Mod(AeroChunk.MOD_ID)` 双端；SaveSync 是纯客户端模组，建议 `dist = Dist.CLIENT`。构造函数注入 `ModContainer`、`IEventBus` 在 1.21.1 可用（AeroChunk 使用 `public AeroChunk(final ModContainer modContainer, final IEventBus modBus)`）。

### 4.2 注册代码

```java
@Mod(value = SaveSyncMod.MOD_ID, dist = Dist.CLIENT)
public final class SaveSyncMod {
    public SaveSyncMod(ModContainer container, IEventBus modBus) {
        // COMMON 配置：config/savesync-common.toml（也可用 CLIENT 类型；见 CONTRACT §8.1）
        container.registerConfig(ModConfig.Type.COMMON, SaveSyncConfig.SPEC);
        // Mods 菜单 → SaveSync → Config → 通用配置界面
        container.registerExtensionPoint(IConfigScreenFactory.class,
                (mc, parent) -> new ConfigurationScreen(container, parent));
        // 事件/命令/生命周期初始化...
    }
}
```
- `modBus` 上监听 `ModConfigEvent.Loading` / `ModConfigEvent.Reloading` 以刷新缓存（`SyncService` 不需要重建；`RemotePolicy` 每次构造 SyncService 时从配置读取；配置界面修改后 `.get()` 即时生效；可监听 `Reloading` 清缓存并 WARN 需重开世界以应用 autoPull 等）。`ModConfigEvent` 位于 `net.neoforged.fml.event.config.ModConfigEvent`。
- 配置文件必须 `registerConfig` 才会被 NeoForge 创建/加载，否则 ConfigurationScreen 显示“not loaded”且按钮禁用。
- 配置翻译键（可选美化）：`savesync.configuration.title`、`savesync.configuration.section.savesync.common.toml.title`、`savesync.configuration.section.savesync.common.toml`、以及各键 `savesync.configuration.<key>`；缺失时 ConfigurationScreen 回退显示 key 名（可接受）。中文 `zh_cn.json` 可选。
- 【需实机】验证：Mods 菜单列出 SaveSync → Config 按钮出现并可打开；修改 `managedRemotes`/`autoPush` 保存后生效。

---

## 5. 命令注册（实证）

- 客户端命令事件：`net.neoforged.neoforge.client.event.RegisterClientCommandsEvent`（`extends Event`），字段 `dispatcher: CommandDispatcher<CommandSourceStack>`、`context: CommandBuildContext`；方法 `getDispatcher()`、`getBuildContext()`。类注释：在主事件总线（`NeoForge.EVENT_BUS`）上、仅逻辑客户端触发。
- 注册（在 mod 构造器）：
  ```java
  NeoForge.EVENT_BUS.addListener((RegisterClientCommandsEvent event) -> SaveSyncCommands.register(event.getDispatcher()));
  ```
  或 `@EventBusSubscriber(modid = SaveSyncMod.MOD_ID, bus = Bus.GAME, value = Dist.CLIENT)` 类里 `@SubscribeEvent public static void onRegisterClientCommands(RegisterClientCommandsEvent event)`。`EventBusSubscriber` 的 `value`/`bus` 参数在 1.21.1 可用（AeroChunk 用构造器 `NeoForge.EVENT_BUS.addListener` 注册 `RegisterCommandsEvent`；我们这一路同理）。
- `dispatcher.register(Commands.literal("savesync").then(...))`；`CommandSourceStack source` 的 `sendSuccess(Supplier<Component>, boolean)` 在客户端命令里显示到聊天栏/日志；服务端集成世界内也可用。`/savesync` 主要在世界内/聊天用；**标题界面**没有聊天输入 → 用 `SaveSyncScreen`（标题按钮）提供 pull/push/retry/init 与列表。
- 是否同时注册服务端命令 `RegisterCommandsEvent`？**不需要**：客户端命令在单机聊天中即可执行，避免重复注册冲突；若发现客户端命令在单机内不可用（【需实机】），再补 `RegisterCommandsEvent`（游戏总线）并注意重复时只注册一次。`RegisterCommandsEvent` 的 `getDispatcher()` 同为 `CommandDispatcher<CommandSourceStack>`。
- 命令实现必须异步：`source.sendSuccess(...)` 初始回复后提交 worker；完成后主线程 `Minecraft.getInstance().execute(() -> source.sendSuccess(...))` 或直接向当前玩家发送 `Component`（`Minecraft.getInstance().player.displayClientMessage`）；世界已关闭时回退日志。

---

## 6. 标题界面/暂停菜单按钮（可选项，非同步关键路径）

- 标题界面加 “SaveSync” 按钮：
  - 方式 A：`ScreenEvent.Opening` 监听 `TitleScreen`？`Opening` 不能改 Screen 内容；应在 `ScreenEvent.Init.Post` 里判断 `event.getScreen() instanceof TitleScreen`，`event.addListener(...)` / `((TitleScreen) screen).addRenderableWidget(Button...)`。`ScreenEvent.Init.Post` 提供 `addListener`（添加 `GuiEventListener`）/`addRenderableWidget`? 在 1.21.1 NeoForge `ScreenEvent.Init.Post` 有 `getScreen()`、`getListenersList()`、`addListener(...)` 等；可用 `screen.addRenderableWidget(Button.builder(...).bounds(...).build())`（`Screen.addRenderableWidget` 在 init 后调用需谨慎，通常用 `event.addListener(widget)` + 直接 `screen.addRenderableWidget`? 需实机核对）。**可选增强，不阻塞核心**；MVP 的标题界面入口通过 **Mods 菜单 Config** 和世界内命令 + 退出自动 push 已可用。若时间紧可只做 Mods 菜单 Config + 世界内 `/savesync` + 退出自动 push。
  - 方式 B（更稳）：`ScreenEvent.Init.Post` 中 `event.addListener(new Button(...))`，按钮坐标用 `screen.width/2 - 100, screen.height/4 + ...`；按钮 `onPress` → `mc.setScreen(new SaveSyncScreen(screen))`。`SaveSyncScreen` 自行扫描/列出受管存档、按钮触发 pull/push/retry。
- 暂停菜单按钮（世界内）：在 `PauseScreen` 的 `ScreenEvent.Init.Post` 添加“SaveSync 状态”按钮 → 打开只读状态界面（当前存档 `status()` + 上次同步结果 + 提示退出后自动 push）；世界内禁止 pull/push 当前存档（按钮置灰/调用被 core 拒）。
- `ScreenEvent.Opening` 常见用途是“取消打开某 Screen”（可取消）或做全局统计；**不用于存档列表刷新**。世界退出后 `SelectWorldScreen` 会重新创建/刷新列表（vanilla 行为）；无需我们干预。

---

## 7. Mixin 注册（1.21.1）实证细节

### 7.1 `neoforge.mods.toml`

AeroChunk（1.21.1，NeoForge 21.1.265，ModDevGradle 2.0.148，已构建/运行）：
```toml
modLoader = "javafml"
loaderVersion = "[4,)"
license = "PolyForm Shield License 1.0.0"

[[mods]]
modId = "aerochunk"
...

[[mixins]]
config = "aerochunk.mixins.json"

[[dependencies.aerochunk]]
modId = "neoforge"
type = "required"
versionRange = "[21.1.247,)"
ordering = "NONE"
side = "BOTH"
```
SaveSync 版：
```toml
modLoader = "javafml"
loaderVersion = "[4,)"        # 或 builder 已用的 "[1,)" 亦可（NeoForge 21.1.x 接受）；AeroChunk 实证用 "[4,)"
license = "MIT"

[[mods]]
modId = "savesync"
version = "${mod_version}"
displayName = "SaveSync"
...

[[mixins]]
config = "savesync.mixins.json"

[[dependencies.savesync]]
modId = "neoforge"
type = "required"
versionRange = "[21.1.268,)"
ordering = "NONE"
side = "CLIENT"               # 纯客户端模组；或 BOTH（若 @Mod dist=CLIENT 则 CLIENT 更准确）
...
```
> `[[mixins]]` 是 NeoForge 1.21.1 原生支持的 TOML 语法（AeroChunk 实证；NeoForge ModInfo 解析）。**不要**再用旧 Forge 的 `MixinConfigs` manifest 属性 / `@Mod` 里手动 `MixinEnvironment`。

### 7.2 `src/main/resources/savesync.mixins.json`

```json
{
  "required": true,
  "package": "dev.savesync.mixin",
  "compatibilityLevel": "JAVA_21",
  "minVersion": "0.8",
  "client": [
    "WorldOpenFlowsMixin"
  ]
}
```
- 对照 AeroChunk 可用配置：`{"required": true, "package": "dev.aerochunk.mixin", "compatibilityLevel": "JAVA_21", "minVersion": "0.8", "mixins": ["PhysicsChunkTicketManagerAccessor", "PhysicsChunkTicketManagerMixin", "DistanceManagerAccessor"]}`。
- 本模组的目标类是客户端专属 `WorldOpenFlows`，应放入 `"client"` 数组（Sponge Mixin 标准字段；NeoForge 21.1.1 内置 Mixin 0.8.x 支持）。【需实机】第一次 `runClient` 确认日志有 `WorldOpenFlowsMixin` apply 成功、无 “target not found / invalid” 警告；若发现 `client` 数组在 NeoForge 未生效（不太可能），把类名移到 `"mixins"` 数组（纯客户端类在专用服务器不加载则无害；若服务端报 target not found 则用 `@Mod(dist=CLIENT)` 避免专用服务器加载本模组）。
- Mixin 类必须是无参/隐式无参构造的 abstract class；`@Inject` 处理方法是 `private void ...(..., CallbackInfo ci)`；不要调用 `@Shadow` 字段/方法（不需要）。不添加 `refmap`；NeoForge 1.21.1 运行在 Mojang 官方映射名（AeroChunk 直接 `method = "update"` 已实证可用）。

### 7.3 构建依赖

- **无需额外依赖**：`org.spongepowered.asm.mixin.*` 由 NeoForge 用户开发依赖传递提供（AeroChunk `build.gradle` 没有任何 mixin 依赖/annotationProcessor，Mixin 编译通过且运行）。不要复制 AeroChunk 的 `compileOnly files('libs/sponge-mixin...')`（那是为 Sable 外部库额外加的；我们不用）。
- 不需要 `mixin { add sourceSets.main, refmap }`（这是 Fabric Loom 的配置；NeoForge/ModDevGradle 不需要）。
- 唯一要确认：`processResources` 不要过滤 `savesync.mixins.json`；`neoforge.mods.toml` 的 `${...}` 展开正常（builder 已处理）。
- Mixin 打包在 jar 根（`savesync.mixins.json` → `src/main/resources/`）。

---

## 8. 事件/监听器清单（mod-dev 可直接照做）

| 监听 | 总线 | 时机/用途 | 线程 | 注意 |
|---|---|---|---|---|
| `WorldOpenFlowsMixin`（Mixin，非事件） | — | 打开受管世界前拦截 → 异步 `startSync` → 放行/确认/错误 | 客户端主线程（HEAD）；后台 worker 做同步 | 唯一自动 pull 拦截；不阻塞；bypass 重入 |
| `ServerStoppedEvent` | `NeoForge.EVENT_BUS`（GAME） | 集成服务器完全停止（含 lock 释放）→ `setWorldActive(false)` + 提交 `autoPush` | 服务器线程（同步）→ 提交 worker | 只做内存/提交；`getWorldPath(LevelResource.ROOT)`；不用 `getServerDirectory()` |
| `RegisterClientCommandsEvent` | `NeoForge.EVENT_BUS`（GAME） | 注册 `/savesync …` | 客户端主线程 | `getDispatcher()` |
| `ModConfigEvent.Loading` / `.Reloading` | mod 总线（`IEventBus`，`Bus.MOD`）或 `@EventBusSubscriber(bus=Bus.MOD)` | 配置加载/重载后刷新 `RemotePolicy`/缓存、WARN | 主线程/加载线程 | 不要做 I/O |
| `GameShuttingDownEvent`（可选） | `NeoForge.EVENT_BUS` | 仅设置 `exiting=true` 提示；不等待 push、不触发 push | 客户端主线程 | 不用于同步 |
| `Runtime.addShutdownHook`（推荐） | JVM | 退出前 `awaitIdleForExit(≤20s)`，超时则 `close()` 中断 | shutdown hook 线程 | 不对 MC 类做依赖；仅日志/等待 |
| `ScreenEvent.Init.Post`（可选 UI） | `NeoForge.EVENT_BUS` | 标题界面/暂停菜单加 SaveSync 按钮 | 客户端主线程 | 可选增强，不阻塞核心 |
| `ClientTickEvent.Post`（可选） | `NeoForge.EVENT_BUS` | 轮询 worker 完成状态以更新 UI（若不用 `mc.execute` 回调） | 客户端主线程 | 轻量；不调用 core 阻塞方法 |
| `ModConfigEvent` | 见上 | 见上 | | |

**建议初始化顺序（mod 构造器）**：
1. `container.registerConfig(ModConfig.Type.COMMON, SaveSyncConfig.SPEC)`；
2. `container.registerExtensionPoint(IConfigScreenFactory.class, ...)`；
3. 注册 `ServerStoppedEvent`、`RegisterClientCommandsEvent`（`NeoForge.EVENT_BUS.addListener`）；
4. 创建 `SaveSyncRuntime`（worker 单线程 daemon executor、扫描缓存、服务缓存）；
5. 注册 shutdown hook；
6. `RemotePolicy` 从配置读取（配置未加载时懒加载/默认值；`ModConfigSpec` 值在 Loading 后可读）。

> 若 mod 构造器里读取 `ModConfigSpec` 的 `.get()` 时报“not loaded”，改为在 `ModConfigEvent.Loading` 后初始化 runtime，或把 runtime 初始化延迟到首次使用（构造器只做注册）。

---

## 9. 需实机验证清单（交给 test-dev / e2e）

| # | 验证 | 判定 |
|---|---|---|
| E1 | Mixin 成功注入 `WorldOpenFlows.openWorld` | `runClient` 日志无 Mixin 错误；点击受管存档出现 SaveSync 加载界面（而非 vanilla 直接读档） |
| E2 | 打开前安全快进 | 本地 behind+clean，开世界前自动 `fetch/ff` 并进入；`session.lock` 不再被提前占用；进世界前日志有 `FAST_FORWARDED` |
| E3 | 脏存档确认 | CASE2/CASE4 默认弹确认且未改任何文件；选“用远程覆盖/强制合并”后行为符合契约；取消→回存档列表 |
| E4 | 非受管只展示 | 对没有 `.git` / remote 不匹配的存档生活区：点击打开不弹 SaveSync 界面、不执行任何 git；扫描/命令只展示 |
| E5 | 退出后 push | 退出世界后 `ServerStoppedEvent` → autoPush 成功；push 期间 `session.lock` 可获取；无 `SESSION_LOCK_HELD` 永久失败 |
| E6 | 退出客户端等待 | 关窗口退出时 shutdown hook 等待 push 完成/超时才退；下次启动 `pendingRemaining==0` 或能补推 |
| E7 | 世界内禁止 pull | 世界打开时 `/savesync pull <当前存档>` 被拒；`setWorldActive` + 锁探测均生效 |
| E8 | Mods Config | Mods 菜单 → SaveSync → Config 打开 `savesync-common.toml` 键可编辑保存；无 token 显示 |
| E9 | 命令 | `/savesync status|scan|list|pull|push|retry` 在单机聊天可用；异步、不卡主线程；中文输出 |
| E10 | 重入/BUSY | 同步尚未结束时再次打开/再次触发，返回/提示 BUSY，不并发改档；取消/关闭后无残留锁/线程 |
| E11 | 动态配置 | 修改 `managedRemotes` 后（重载/重启）扫描结果变化；**默认 allowlist 为存档仓 `https://github.com/Mr-J-D-J/Structure-1.git`（用户决定为公开仓；不在 known-public）**：origin=Structure-1 的存档为 MANAGED，`allowPublicRemoteSync=false` 不得误拦；origin=模组源码仓 `save-sync-mod` 的存档（不在默认 allowlist，且属 known-public）显示 `PUSH_BLOCKED_PUBLIC_REPO`，不发送任何 push；显式 `allowPublicRemoteSync=true` 且把 `save-sync-mod` 加入 allowlist（不在 pushBlockedRemotes）时才按普通仓处理。README 记录 Structure-1 可见性/GitHub 限制 |

> 实机测试实例（用户 2026-12-29 澄清）：`D:\PCL_2.14.0.0\.minecraft\versions\1.21.1-NeoForge_21.1.268-test`；E 盘 `E:\save-sync-save-copy\联机` 先作为存档仓库（git 根）实验；D 盘原始存档最后阶段才适配。下文 E2–E11 的“受管测试存档”用该 `-test` 实例/小副本 + 本地 bare 测试仓或公开 Structure-1 存档仓（原写“私有 Structure-1 测试仓”，已按用户最终决定更正为公开），勿向公开模组仓 push 存档。

---

## 10. 证据摘录索引

- `WorldOpenFlows.java:257–263`：`openWorld` 方法体与调用顺序；`:340–376` 后续加载；`:454–456` `doWorldLoad`。
- `LevelStorageSource.java:347–355, 411–421, 646–649`：`validateAndCreateAccess` → `LevelStorageAccess` → `DirectoryLock.create` → `close()`。
- `DirectoryLock.java`：`LOCK_FILE="session.lock"`、`create`、`isLocked`、`close`。
- `MinecraftServer.java:592–646`：`stopServer()`；`:741–760`：`runServer()` finally 中 `handleServerStopped`；`:1125–1127`：`isShutdown()`；`:1954–1956`：`getWorldPath`；`:907`：`getServerDirectory()`。
- `IntegratedServer.java:154–157`：`getServerDirectory()` 返回 `gameDirectory`（陷阱）。
- `ServerLifecycleHooks.java:116–135`：`handleServerStopping`/`handleServerStopped` 派发。
- `Minecraft.java:1078–1106` `destroy()`；`:1608–1611` `stop()`；`:2146–2204` `disconnect()`；`:2066–2136` `doWorldLoad`；`:992–994` `getLevelSource()`；`:2062–2064` `createWorldOpenFlows()`。
- `WorldSelectionList.java:516`：`this.minecraft.createWorldOpenFlows().openWorld(this.summary.getLevelId(), ...)`。
- `Main.java:230, 236`：`minecraft.run(); ... minecraft.destroy();`。
- `IConfigScreenFactory.java`、`ConfigurationScreen.java:270, 285–315`、`RegisterClientCommandsEvent.java`、`ServerStoppedEvent.java`、`GameShuttingDownEvent.java`、`ServerLifecycleHooks.java`（21.1.268 与 265 相同）。
- AeroChunk 模板：`E:\JavaProjects\AeroChunk\src\main\resources\META-INF\neoforge.mods.toml`、`...\aerochunk.mixins.json`、`...\dev\aerochunk\mixin\PhysicsChunkTicketManagerMixin.java`、`build.gradle`。
- FML loader 4.0.45：`javap net.neoforged.fml.ModContainer`、`javap net.neoforged.fml.common.Mod`。

---

## 11. 2026-12-30 追加事件时机（T10–T14：20s 门禁/取消、独立 helper、冲突 IPC、journal）

> 权威语义见 `CONTRACT.md §11`，组件见 `ARCHITECTURE.md §7`，实现细节见 `MOD-NOTES.md`/`HELPER-NOTES.md`。以下为**设计/实现时机**；新版实机 E2E 结果以 `E2E-REPORT.md` 为准，未实测项不写“已验证”。

### 11.1 打开受管世界：HEAD 拦截 → journal/冲突检查 → 门禁 → helper 启动

1. `WorldOpenFlows.openWorld(worldName, onFail)` 的 HEAD（客户端主线程，`Minecraft` 已切到加载屏之前）→ `OpenGateCoordinator.tryIntercept`。
2. `tryIntercept`：解析 `saveDir` → `managedByDir`（不在扫描快照/未受管 → 返回 false，原版直接打开；**不读 helper/journal**）→ **先查 helper/journal**（顺序见 §11.5；均在 `autoPullEnabled()` 判断之前）：
   - journal `CANCEL_PENDING` → 「上次取消尚未完成」界面（不 startSync/openWorld）；
   - 外部活跃 helper（或 T14 resume helper 处于写阶段）→ `HelperConflictScreen`（不 startSync/openWorld）；
   - 未完成 journal 且无活跃 helper → 「分片推送未完成」界面；
   - 无冲突/无未完成 journal 且 `autoPull=false` 或 `enabled=false` → 返回 false，原版直接打开（不 startSync、不启 helper）。
3. 命中受管且 `enabled && autoPull` → 切 `SyncGateScreen(PROGRESS)`；`startPull`：读 `startupTimeoutSeconds`（clamp 5–300）、`generation++`、`deadline = nanoTime + timeout` → 提交 worker `pullBlocking`（`startSync`）；`SyncGateScreen.tick()` 每帧按 deadline 更新阶段/进度/剩余秒；到 deadline 且仍 PROGRESS → `onTimeout`（见下）。
4. 后台结果经 `Minecraft.getInstance().execute(...)` 回主线程 → `handleResult` 仅当 `!cancelled && generation == session.generation` 生效（否则丢弃，绝不 `openWorld`）：
   - `PROCEED` → `proceed()`：`enterWorld(worldActive=true)` → `BYPASS` 重入标记下调用原版 `openWorld` → **返回正常后**（非离线）调用 `runtime.startHelperForWorld(save)`（`HelperLauncher` 启动独立 JVM，非阻塞、失败只 WARN）；`openWorld` 抛异常 → `abortEnterWorld` 复位并显示「打开世界失败」。
   - `NEEDS_CONFIRM` → 清 deadline → `SyncGateScreen` CONFIRM（**不计时**）；用户选「强制合并/覆盖/保留本地」→ 再次 `startPull`（新 deadline/generation）；「取消并返回存档列表」→ `onCancel`。
   - `BLOCKED` → 清 deadline → ERROR（不计时；`FETCH_FAILED`/`GIT_TIMEOUT` → 标题「无法连接 GitHub」；`BUSY` → 标题「上一同步操作仍在收尾（BUSY）」）；可「重试」（新 generation/deadline）或「返回存档列表」（`onCancel`）；仅白名单错误/分叉可「仍要进入」→ `session.offline=true` → `proceed`（不启动 helper）。
5. **取消确认**：PROGRESS 点「取消」/Esc → `onCancelRequested`：记录剩余纳秒、清 deadline、`dialogOpen=true`，切到原版 `ConfirmScreen`（标题「中止同步并返回存档列表？」；按钮「中止并返回存档列表」/「继续等待」）。确认 → `onCancel`：`cancelled=true; generation++; deadline=0` → `runtime.cancelRunning(save)` → 回原界面 + `onFail` 刷新列表（不打开世界）；继续等待 → `dialogOpen=false`、`deadline = now + 暂停时剩余`、回门禁界面（剩余为 0 时下一帧立即超时）。
6. **超时**（`SyncGateScreen.tick()` 检测到 PROGRESS 且 `now >= deadline` → `OpenGateCoordinator.onTimeout`）：清 deadline/paused、`generation++`（使在途/迟到结果失效）、`cancelRunning(save)`、日志 `打开前更新检查超时（N 秒）：已请求中止后台操作，cancelRunning=…；不会打开世界 [存档]`、聊天 WARN `[存档] 无法连接 GitHub：N 秒内未完成更新检查，已中止本次同步；未打开世界。` → `showError("无法连接 GitHub", …, null)`（无「仍要进入」；不置 cancelled，可重试）。`result=null` 保证离线跳过按钮不出现。
7. **迟到结果**：取消/超时后 generation 已变或 `cancelled`，`handleResult` 直接 return；已在 worker 中完成的 Git 效果保留（不回滚），但不会 `enterWorld`/`openWorld`；`worldActive` 不会残留。
8. **重试**：ERROR 阶段「重试」→ `onRetry`：`offline=false; lastResult=null; startPull(DEFAULT)` → 新 generation + 新 deadline（重新读取配置）；若上一次取消/超时后的后台操作尚未退出，core 可能返回 `BUSY` → ERROR 标题「上一同步操作仍在收尾（BUSY）」→ 可继续点「重试」，不卡死。
9. **证据**：`test-logs/mod-h-t13-harness.log`（47/47，含 helper 启动→WAITING→onWorldStopped 跳过进程内→control 取消→真实 ack→helper 退出→兜底 in-process push→外部 fake state 冲突/ack 语义）；`test-logs/mod-h-runtime-harness.log`（33/33）；`test-logs/acceptance/` 的 `CancelRunningAcceptanceTest`、`HelperIpcAcceptanceTest`、`NewDefaultsAndGateAcceptanceTest`（以最终 TEST-REPORT 为准）。**真实客户端 20s 倒计时/取消/超时界面**由 e2e-h 用新 jar 实测（结果见 E2E-REPORT 新章节）。

### 11.2 退出世界（回标题）：helper 存活 → 跳过进程内推送；否则兜底

1. `ServerStoppedEvent`（服务器线程；集成服务器完全停止、存档保存完成、`session.lock` 释放）→ `SaveSyncClient.onServerStopped` **直接**（不排队到客户端主线程）调用 `runtime.onWorldStopped(server.getWorldPath(ROOT))`。
2. `onWorldStopped`：核对 `activeSave` → `setWorldActive(false)` → 清 `activeSave/worldSessionOpen/offlineSession`；`managedByDir(stopped)` 兜底解析；非受管/未跟踪且非受管 → 忽略；`offline` → 跳过并提示；`!enabled || !autoPush` → 提示未启用。
3. **`isHelperStarted(stopped)` 实际存活**（保存的 `Process.isAlive()`，或 state 显示 `gamePid == 当前 JVM pid && 非终态 && helperPid 存活/startInstant 匹配`）：
   - **真** → **只复位状态，跳过进程内 autoPush**；chat `[名] 世界已关闭；已交给独立 helper，待游戏进程退出后提交推送（若 helper 异常退出，下次启动/退出仍会补推）。`；log `退出世界：本存档 helper 仍存活（独立进程）；已交给独立 helper，待游戏进程退出后提交推送；跳过进程内 autoPush：<path>`；`remember` 摘要。**不会出现** `世界已关闭，开始后台自动提交与推送…`。
   - **假**（helper 未启动/已死/已取消终态/`autoPull=false` 无 helper）→ 原流程：chat `[名] 世界已关闭，开始后台自动提交与推送…` → worker `autoPush()` 兜底。
4. 正常流程：**此时没有推送**；helper 仍在 `WAITING_FOR_GAME_EXIT`，等待游戏 JVM 退出（见 §11.3）。同局再次进入同一存档：自有 helper（`gamePid == 当前 pid`，WAITING）不算冲突、不重复启动；再次退出仍跳过进程内。
5. **证据**：`test-logs/mod-h-t13-harness.log`（S7/S8：退出后会话清空、helper 仍 WAITING；F1–F5：helper 死 → 进程内 autoPush 兜底并成功；C1–C8：control 取消→ack CANCELLED→helper 退出；X1–X12：外部/自有/PID 复用/终态冲突判定）；新 jar 的实机退出流程待 E2E。

### 11.3 游戏进程退出：shutdown hook（有界）与 helper 父进程检测（独立 JVM）

- **shutdown hook**（游戏 JVM）：`onJvmShutdown` → `worker.shutdown()` → `awaitTermination(20 s)` → 超时 WARN 并 `shutdownNow()` + 1.5 s → `closeServices()`。helper 存活时通常没有进程内 autoPush 任务（等待几乎为 0）；兜底场景（helper 未启动/已死）若进程内在推，超时中断、本地提交保留。
- **helper 进程**（独立 JVM；由 `HelperLauncher` 以 `ProcessBuilder` detach 启动，`stdout/stderr=DISCARD`、`stdin` 关闭、不 `waitFor`）：`ParentWatch` 用 `ProcessHandle.of(parentPid)` + `isAlive()` + 启动时刻防 PID 复用；启动立即检查一次（父已死立即处理，不等待 interval），之后每 `--interval-seconds`（默认 15，5–120）轮询。
- **父进程退出后**（正常退出/强杀/崩溃）：helper 进入 `GAME_EXITED` → `SYNC_BEGIN` → `autoPush()`（提交/分批推送/无变化；T14 写 journal）→ `SYNC_DONE` → 终态 `DONE`/`NO_CHANGES`/`CANCELLED`/`FAILED` → 托盘通知（可用时）→（仅托盘可用且 `--tray true`）dwell 6 s → 退出。强杀/崩溃时只推磁盘上已保存的数据；未落盘的世界改动丢失。
- **helper 不可用/死亡**：启动失败只 WARN；已启动后死亡 → 退回标题的进程内兜底（若当时还活着）/下次启动补推/手动 retry；若 helper 在游戏退出后死亡，无进程内兜底（游戏已退出）→ 下次启动（`AHEAD` 补推）或手动。`autoPull=false` 未启动 helper 时，强杀/崩溃无补推。
- **证据**：`test-logs/helper/`（core-h harness 的 WAITING/PUSHING/ALREADY_DONE 等）；`test-logs/mod-h-*-harness.log`；**真实游戏进程退出后 helper 推送/托盘**待新 jar E2E（E2E-REPORT）。

### 11.4 IPC 轮询/心跳/超时时间线（T13）

| 项 | 值 | 说明 |
| --- | --- | --- |
| helper 写 state 心跳 | 约 2 s（`HEARTBEAT_INTERVAL_MS=2000`） | `updatedAtMs` 更新；`startedAtMs` 固定 |
| cancel watcher 轮询 control | 约 300 ms（`CONTROL_POLL_INTERVAL_MS=300`） | 独立 daemon 线程，从 helper 启动即运行 |
| 冲突界面轮询 ack | 约 150 ms（`ACK_POLL_INTERVAL_MS=150`），非阻塞 tick | 写 control 后开始；最长 `ACK_TIMEOUT_MS=4000`（4 s，无配置键） |
| 心跳过期阈值 | 10 s（`HEARTBEAT_STALE_MS=10000`） | **仅警告**（界面显示“心跳已超过 10 秒未更新；仍保守禁止进入”），不解除冲突 |
| PID 启动时刻容差 | 10 s（`PID_START_TOLERANCE_MS=10000`） | 防 PID 复用；明显不符视为 helper 已死 → 放行 |
| 冲突界面阶段 | CONFLICT → REQUESTING → CANCELLED / COMPLETED / FAILED | Esc/关闭：CONFLICT=等待；其它阶段=返回列表（已写 control 仍由 helper 处理） |

### 11.5 T14：journal/总超时/续推/续取消的时间顺序（实现语义）

1. **分批推送（helper 内 `autoPush`）**：每批 `commit` 后写 journal `<repo>/.git/savesync/push-journal.json`（batch `COMMITTED` + sha）；`push` 成功后标 `PUSHED` 并累计 `pushedBatches`/`pushedBytes`；全部完成 → journal `COMPLETED`。失败/取消/超时 → 落盘相应 phase（`FAILED`/`CANCELLED`/`CANCEL_PENDING`/`TIMED_OUT`）。已 `PUSHED` 不重推。终态 `COMPLETED`/`CANCELLED` 的 journal 保留在磁盘、门禁忽略。
2. **helper 总超时**：`--timeout-seconds`（默认 3600，来自 `[helper].timeoutSeconds`，CLI 允许 5–86400 供仿真）**从实际开始同步（父进程退出 / `--resume` 启动）起算，不含 `WAITING_FOR_GAME_EXIT`**；到点 → `cancelRunning()` → autoPush 返回后写 journal `TIMED_OUT`、state 终态 `FAILED`、托盘「后台推送超时，未完成批次已保留」、helper 自行退出（exit 1，不改写已推批次）；成功/取消/失败/超时终态后 helper 均自关。
3. **取消**：watcher 收到 control → journal **立即** `CANCEL_PENDING`、`cancelRunning()`，预算 = `cancelSeconds(remainingBytes)`；预算内成功 → journal `COMPLETED` + ack `ALREADY_DONE` + exit 0；预算内失败/被取消 → journal `CANCELLED` + ack `CANCELLED` + exit 0；**超预算未完成** → journal 保持 `CANCEL_PENDING`、ack `CANCEL_FAILED`、state `FAILED`、通知「取消超时，尚未确认完成；未完成批次已保留。」、helper 自行退出 exit 1（之后由用户“继续取消”确认；该强制超时路径为设计+单测，E2E 待验证）。门禁侧原 4 s ack 超时 → 回列表；下次点存档读到 `CANCEL_PENDING` → 优先显示「上次取消尚未完成」界面（先于活跃 helper 冲突）。
4. **上次取消尚未完成**：`PendingPushScreen(cancelPending=true)`；按钮「继续取消并返回」→ 若 helper 活跃发取消（新 requestId）并等 `cancelSeconds`（20–180 s，非阻塞）；无 helper → journal 标 `CANCELLED`；返回列表，不打开世界；再次超时保持 `CANCEL_PENDING` 回列表；等待中离开也保持 pending；journal 缺失/已终态视为完成。
5. **未完成 journal**（`TIMED_OUT`/`INTERRUPTED`/`FAILED`/`ACTIVE` 但 helper 已死）：`PendingPushScreen(cancelPending=false)`「分片推送未完成（已推 k/N 批，剩余 m 批约 X，预计继续推送约 T）」→「继续推送并返回」：`runtime.startResumeHelper` 启动 `PushHelperMain --resume --timeout-seconds <resumePushSeconds> --journal-file <abs>`（不等待 parent，立即续推；仍要求 `--repo`/`--parent-pid` 当前 pid；启动即写 state `PUSHING`、journal `ACTIVE`；后台运行；返回列表；下次点击命中活跃 resume helper → 冲突界面）；或「取消推送」：无活跃 helper → journal `CANCELLED` → 返回列表 → 下次正常门禁。
6. **`HelperTimeouts`**：`resumePushSeconds = clamp(30 + ceil(bytes / 524288), 30, 3600)`；`cancelSeconds = clamp(20 + ceil(bytes / (16*1024*1024)), 20, 180)`。
7. **边界**：已推批次不可 force 撤回；取消只中止当前/后续；本地提交保留；下次正常门禁/autoPush/`--resume` 可能补推剩余本地提交与剩余工作区改动（彻底不自动推关 `autoPush`）；未提交剩余批次的 journal 精确字节可能简化（以 HELPER-NOTES/测试报告为准）。
   - **取消时序的远端一致性（E2E 发现 → 已修复 → G 组回归 PASS → 候选 `C88F1EC6` 实机复测进行中）**：慢 `pre-receive` 时取消本地 `git push` 后，`receive-pack`/hook 子进程可能仍在运行，hook 结束后远端 `main` 仍更新（旧 `EC4F24BC` 实测）。修复：取消时递归杀 **Git 进程树**并等整树退出；取消完成前后做**只读远端对账**——post-receive 窗口/远端已更新 → 该批按已推送处理（`COMPLETED`/`DONE`/`NO_CHANGES`、ack `ALREADY_DONE`、exit 0），不得“CANCELLED + 仍待推”、重试 `noChanges` 不重复 push；确认未写入 → `CANCELLED`+ack `CANCELLED`（部分已推时计数按实际修正）；**对账不确定 `outcomeUnknown` → ack `CANCEL_FAILED`、journal `CANCEL_PENDING`、state `FAILED`、exit 1，不宣称已取消**。回归 G-03/G-04 均 PASS（`run-g5-180549`）；以 `C88F1EC6…` 实机复测与最终全量为准。
8. **证据**：`test-logs/mod-h-t13-harness.log`（47/47，T13）；T14 的 journal/resume/timeout 夹具（`test-logs/helper/`、`test-logs/acceptance/`、`docs/HELPER-NOTES.md`）与真实客户端 E2E（`E2E-REPORT.md` 新章节）待最终落盘；本文件不预先声称上述 20s 门禁/helper/journal 时序已实机验证——以 TEST-REPORT/E2E-REPORT 为准。

### 11.6 旧基线 E2E（FE21ACD6，2026-12-30 解锁复测）与本文件的关系

- A/B/C/D 的旧最终 jar 实测（`e2e-final-01/02`、`e2e-final-c-plain/other`）验证的是 **2026-12-29 的 75/75 包**（无 20s 门禁/helper/冲突/journal）；时间线见 `E2E-REPORT.md §12`。
- 新增功能的事件时机以本节 + `ARCHITECTURE §7` 为准；实机结果等新 jar E2E 后补入 `E2E-REPORT.md` 新章节与 README/DEPLOYMENT 状态表。

---

## 12. 2026-12-30 追加事件时机（T15–T21：归档重开 Archive & Reopen / ADOPT）

> 契约：[ARCHIVE-REOPEN.md](ARCHIVE-REOPEN.md)；实现：[ARCHIVE-CORE-NOTES.md](ARCHIVE-CORE-NOTES.md)、[MOD-NOTES.md](MOD-NOTES.md)（T16 增补）、[ARCHIVE-WORKFLOW-NOTES.md](ARCHIVE-WORKFLOW-NOTES.md)；用户流程：[USER-GUIDE](USER-GUIDE.md#归档重开archive--reopen)。以下为设计/实现时机；**实测结果以 ARCHIVE-TEST-REPORT / E2E-REPORT / 最新报告为准，未实测项不写“已验证”**。

### 12.1 命令 → 5 秒确认窗（模组主线程/worker 线程）

1. 玩家在世界内输入 `/savesync archive <存档名>`（别名 `archive-reopen`；仅世界内、目标≠当前世界）。命令在 **worker 线程**执行 `scanNow` + `ArchiveCommandPolicy` 校验：`[archive].enabled` → 世界内 → 给了目标 → `SaveSelector` 命中 → 受管 → 目标≠当前世界 → 无活跃 archive op → 无活跃 helper → 无未完成 journal。任一失败：聊天栏**红字** `sendFailure(ArchiveCommandPolicy.message(...))`、**不开窗、不入队、不写文件**（顺序见 CONTRACT §12.6 / USER-GUIDE）。
2. 全部通过 → 回客户端主线程打开 `ArchiveConfirmScreen`（窗口 `SaveSync · 归档重开确认`，主标题 `归档重开确认（ARCHIVE）`）。**此时不入队、不写文件、不启动 worker**。
3. 确认窗打开时记 `startNanos = System.nanoTime()`（`ArchiveConfirmTiming.HOLD_MS=5000`）；每帧 tick 计算 `remaining = deadline - now`：按钮 `继续（N 秒）`（N=5→1，向上取整、禁用）→ 到期变 `继续` 并可点；提示 `请先阅读以上说明：「继续」按钮还需等待 N 秒才可点击（防止误触）。` → 到期 `已可点击「继续」；确认后将立即开始，且没有取消入口。`。计时从**建窗**起算，不因重绘/失焦重置；重开窗口重新计 5 秒。
4. 「取消」/Esc：仅关闭窗口回游戏（无任何修改）。点「继续」（仅到期后可点）→ 入队 + 启动 worker（`ArchiveLauncher`）：`startArchive` → `ArchiveStore.enqueueArchive`（写 `QUEUED`，预留 seq）→ `ensureWorker`。成功：聊天 INFO `[X] 归档重开已开始（ARCHIVE，seq=<seq>）：…；后台将先发布 Release，成功后才强推单提交；期间该存档不可进入、确认后不可取消；游戏退出后可续跑；日志：<gameDir>/logs/savesync-archive.log`，关闭窗口。入队失败 → 红字标题「归档重开未能开始」+「重试」/「关闭」+ 聊天 ERROR；已入队但 worker 未起 → 标题「归档任务已入队，但后台 worker 未启动」+「重试启动 worker」/「关闭」（不重复入队；目标已被 Block）。**确认后无取消入口**。
5. 确认后 → 目标在整个 op 活跃期间被 `ArchiveBlockScreen` 挡住（门禁⓪，最高优先；不 startSync/不 openWorld），且启动补推/退出自动推送/启动 helper 跳过该存档。

### 12.2 Worker 生命周期与计时（独立 JVM）

- `ArchiveLauncher.ensureWorker`：先 `ArchiveStore.workerAlive(gameDir)`（`worker.lock` tryLock）→ 有活 worker 直接复用（`alreadyAlive=true`，不重复 spawn）；否则 detach spawn `ArchiveWorkerMain`（`stdout/stderr=DISCARD`、`stdin` 关闭、不 `waitFor`；cwd=gameDir；轻量 JVM `-Xms16m -Xmx96m -XX:MaxMetaspaceSize=96m …`；日志 `<gameDir>/logs/savesync-archive.log`）。调用点：确认归档/ADOPT（`startArchive`/`startAdopt`）与 **`SaveSyncRuntime.start()` 发现 `ArchiveStore.listActive(gameDir)` 非空时自动 ensure**（重启续跑）。
- worker 启动：抢 `worker.lock`（两行 `pid`/`startedAtMs`；抢不到短重试约 6 s 后退出）；扫描 stateDir 非终态 op，按 `createdAtMs` 升序**单进程串行**；无待办退出；终态 op 保留。
- **父进程计时**：worker 以 `--parent-pid` 监视游戏进程——**父进程存活时每步不设超时**（约 24 h 上限）；**父进程退出后**（或 `--no-parent-wait`）从下一步/分片/轮询开始，每步单独超时 = `--timeout-seconds`（=`[archive].chunkTimeoutSeconds`，默认 1800 s，60–7200）。**超时 → 保存 state（保持 active 原 phase）后退出；不写失败结论、不改 main**；下次 worker 启动按 state 续跑。父进程退出后 worker 本身继续运行（独立 JVM），直到无待办或超时/失败退出。
- 托盘通知（core worker）：归档成功/失败/超时、覆盖成功；`traySupported=false` 只写日志。模组聊天 INFO/ERROR 只在开始/拒绝/失败时发（不轮询 worker 状态）。

### 12.3 ARCHIVE 时序（两阶段）

```
t0 确认「继续」→ enqueue QUEUED（seq= max(根目录, 预留)）→ ensureWorker（worker 起来即 QUEUED→PREPARING）
PREPARING: 安全前置复核（受管 allowlist、无活跃 helper/journal、session.lock 可锁、worktree 必须 clean、
            HEAD 含 .github/workflows/<workflow>、remote main 是本地 HEAD 祖先；否则 FAILED 无远端副作用）
           读 seq；构造 C（root commit：工作树 + workflow + seq+1）；写 state（targetSha/tagName/runId/stagingRef/chunk plan）
UPLOADING_CHUNKS: 分片提交链 push 到 refs/savesync-archive/<runId>（chunk 默认 256 MiB；每片成功落盘）
           重跑 ls-remote：==C 跳过 / ==某片从下一片续 / 未知从 0（仅临时 ref force）；最后推 C 到 staging ref
DISPATCHED: 查既有 run（display_title == "SaveSync Archive <tag>"）→ 无则 POST workflow dispatch（ref=main；
            inputs target_sha/source_ref/archive_seq/tag_name/requester/part_mib/run_id）；记录 githubRunId/runUrl
WAITING_RELEASE: 每 ~5 s 轮询 run 状态（直到 success 或 failure/cancelled/timed_out/超时）
           success → GET releases/tags/<tag>：存在且 ≥1 个 <seq>-part- 附件（另校验 part+SHA256SUMS 存在）→ RELEASE_READY
           失败/缺 release/缺附件 → 清理 staging ref + 力所能及的半成品 release → FAILED（不改 main，绝不强推）
RELEASE_READY → FORCE_PUSHING: git push --force origin C:refs/heads/<branch>（C 已在 staging ref；重试先 ls-remote==C 则跳过）
FINALIZING: 本地 reset --hard C（仅目标存档；此时 Block/无 helper/未打开世界）→ 校验 HEAD==C、seq 文件==seq+1、clean
           → best-effort 删 staging ref → COMPLETED → 托盘通知
```

- workflow 侧（`workflow_dispatch` 触发后）：校验输入/tag/ref/C（root、含 workflow+seq）→ checkout C → `git archive` zip（排除 `.github`/seq）→ 分片 + `SHA256SUMS` → 校验 → **v3：先 API 建 tag→C → `POST /releases` 建 draft 并从响应取 id → python3 流式上传 → 校验 → `PATCH draft=false` 发布 → 核对 `releases/tags/<tag>` + `ls-remote` tag==C → 摘要 JSON**（run success 时 release 必为 published 且资产齐全）；失败 trap 清理同名 release 与仅指向 target 的 tag。**只有发布成功且 worker 查到 release 后才强推**。
- 幂等：每步/每片完成即原子写 op；重试按远端查询（stagingRef SHA、main SHA、tag/release 存在、run 名唯一）避免重复副作用；重复 dispatch 由 run 名唯一性避免；重复 force push 同 C 幂等。

### 12.4 ADOPT 时序（其他设备 remote seq > local seq）

```
门禁预检 remoteSeq > localSeq → ArchiveMismatchScreen（无 5 s 倒计时）
  「取消（返回存档列表）」→ 无修改；下次仍提示
  「强行覆盖本地并继续」→ enqueueAdopt（记录 remoteSeq/remoteMainSha/runId）→ ensureWorker；确认后不可取消；目标 Block
ADOPT worker: PREPARING（校验远端/seq；要求无活跃 helper/journal、session.lock 可锁）
  → git clone --depth 1 --single-branch --branch <branch> <originUrl> <gameDir>/savesync-archive-tmp/<repoKey>-<runId>（token env）
  → 校验 clone HEAD==remoteMainSha、seq==remoteSeq、单提交 root、非空
  → 旧存档整目录 rename 到 <gameDir>/savesync-archive-backups/<saveName>-seq<localSeq>-<yyyyMMdd-HHmmss>
  → clone 目录 rename 到原 save 路径 → 清理 state tmpPath → 校验 → COMPLETED → 托盘通知
中断：state 记 subStage/backupPath/tmpPath；重启续跑；已移旧未换入 → 继续或回滚 backup；失败尽量恢复旧存档 → FAILED
成功后：local seq=remoteSeq、HEAD=remoteMainSha、clean；下次点存档预检相等 → 正常门禁（UP_TO_DATE_CLEAN）
```

### 12.5 门禁预检时序（`OpenGateCoordinator.tryIntercept`，主线程 + 后台守护线程）

```
点受管存档（保存世界列表旧 screen 供返回）
 ⓪ ArchiveStore.read(gameDir, save) active? → ArchiveBlockScreen（不 startSync/openWorld）
 ① CANCEL_PENDING → PendingPushScreen(true)
 ② blockingHelperState → HelperConflictScreen
 ③ needsUnfinishedScreen(journal) → PendingPushScreen(false)
 ④ archiveEnabled && enabled && autoPull:
       setScreen(ArchiveCheckingScreen) → 守护线程 ArchiveRemote.read(repo, branch, tokenString)（不阻塞渲染）
       → mc.execute(onArchivePrecheckResult)（generation 匹配且未 cancelled；迟到/取消后结果丢弃）
            MISMATCH → ArchiveMismatchScreen
            EQUAL/LEGACY → 原同步门禁（SyncGateScreen，重新按 20 s 计时）
            read 失败/超时/异常 → 原同步门禁（其 20 s 更新检查显示「无法连接 GitHub」，不直接 openWorld）
       预检期间「取消（返回存档列表）」/Esc → cancelled、generation++、回列表、不打开世界、无 worldActive 残留
 ⑤ SyncGateScreen（原 PROGRESS/CONFIRM/ERROR；20 s 预算、取消确认、helper/journal 规则不变）
```

- 预检网络耗时：本地 `ls-remote`/`show`（≤约 20 s 超时）；GitHub REST（connect 5 s/请求 15 s）；`ArchiveCheckingScreen` **无倒计时**（依赖 core 网络超时），可随时取消。预检只读：不下载存档内容、不改本地、不 startSync。
- `archive.enabled=false`：命令 DISABLED；⓪ 仍 Block；不做 ④（不预检/不提示 ADOPT）；①–③ 不变。`autoPull=false`/`enabled=false`：⓪–③ 仍查；不做 ④；无 active op 时按原逻辑放行原版（`autoPull=false` 保留进程内 autoPush 兜底）。

### 12.6 游戏退出/重启/被杀与归档 worker

- 归档 worker 是**独立 JVM**：游戏退出（正常/强杀/崩溃）**不会终止它**（它只监视 parent 用于“父存活→无超时；父退出→每步超时”）。游戏退出后 worker 继续当前步；若某步/分片/轮询超过 `chunkTimeoutSeconds` → 保存 state（active 原 phase）退出；下次启动游戏（`SaveSyncRuntime.start()` 扫到非终态 op）→ `ensureWorker` 续跑。
- 关机/强杀 worker/崩溃：下次启动游戏自动续（ADOPT 按 subStage/backupPath/tmpPath；ARCHIVE 按 staging ls-remote/main/tag/release/run 状态）；`worker.lock` 若残留旧 pid 则视为无活 worker（`workerAlive` 核对 pid/startInstant）。
- `FAILED` 终态不会自动续；需重新执行命令。强推前失败保证 main 未动；强推后失败以 `ls-remote`/state 判断。
- 没有“游戏关闭后常驻守护/定时重试”：完全关机后无人运行，靠下次启动游戏续；token 用文件最稳。

### 12.7 证据与未验证项

- 自动化：core 单测（`ArchiveStoreTest`/`ArchiveRemoteTest`/`ArchiveNamingTest` + `ArchiveWorkerHarnessMain` 的 mock GitHub API + 本地 bare，覆盖归档/失败清理/续跑/ADOPT/幂等）、mod 单测（`ArchiveGatePolicyTest`/`ArchiveCommandPolicyTest`/`ArchiveConfirmTimingTest`/`ArchiveLauncherTest`）、验收（`ArchiveReopenAcceptanceTest` + `ArchiveMockGitHub`/`ArchiveReopenSupport`）；日志 `test-logs/archive/`、`test-logs/t16-*`、`test-logs/run-*archive*`；报告 `docs/ARCHIVE-TEST-REPORT.md`、`docs/ARCHIVE-CORE-NOTES.md`、`docs/MOD-NOTES.md`（T16 增补）。
- Workflow：真实 Actions 测试（`test-` 前缀 tag/release + `refs/savesync-archive/test-*`；不动 main）见 `docs/ARCHIVE-WORKFLOW-NOTES.md`。
- 实机 E2E：真实客户端 `/savesync archive` → 确认窗 5 s → 后台 → Block → 完成/续跑；Mismatch→ADOPT/取消；**UI 因锁屏未执行（BLOCKED）**；真实 GitHub 主链路/ADOPT 已由 CLI worker 路径实测（`E2E-REPORT.md §16`：run2 `52757949599` COMPLETED、ADOPT `run3-cli-adopt` PASS）。\n- 自动化结果：test-h 全量 `run-full-211711.log` = 38 suites/222 tests/222 passed/0 failed/0 errors/0 skipped（8m38s；acceptance 73 + core 39 + helper 20 + mod 88 + Smoke 2）；test-h Archive 22/22、jar CLI 3/3；core archive 16/16+harness 9/9；mod 88/88+T16 49/49；**builder 最终 clean build 完成（21:27:10–21:35:42，8m31s，EXIT 0）：222/222、38 suites；最终 jar `ACD654C0…`（527,719 B / 21:27:18 / 167 entries / 150 classes）**；E2E-REPORT §16 = 108,796 B / SHA `BCADCB90…`。
- **真实测试（21:25）**：run1 `52755356828`（v2）失败于 draft-id bug（worker 失败路径/清理正确、main 未动）；v3 修复后 **run2 `52757949599` = COMPLETED**（非 main `archive-e2e`；C=`adf4db23…`、tag `0-adf4db23…-SaveSync-2026-12-30-21.15`、Release 503958906、assets `0-part-001.zip` 1.95MB + `0-SHA256SUMS.txt`、main `384914a` 未变、本地 HEAD=C/seq=1/clean、trayShown=true）；**真实 ADOPT（CLI worker 路径）= PASS**（旧 `ArchiveOldLocal` → 备份 `ArchiveOldLocal-seq0-20261230-212314` → 换入 C/seq1、trayShown=true）；workflow-h 另有 v3 `test-` 成功 run `52757490592`（多片 2 片/34 项核对 PASS、测后清理）及真实 run4 `part_mib=2000` 拒绝、run5 不存在 source_ref 拒绝、run6 拒绝覆盖已存在 tag（既有 release 字节级未变）——均无 main 改动；**未在真实 Actions 注入**上传中途失败/发布后核对失败/PATCH 失败（本地 mock 三类故障注入全 PASS）、cancel/超时 trap；**正式 main 全量归档（2.19GB、默认 part_mib=1800）未做**；最接近为 run7=`test-big1`（run `52759531930`；main 全量快照 4,233 文件/2.19 GB 的 root C `2faf4798…` + seq=1；part_mib=64 → **24 片：23×64 MiB + 11,988,422 B + SHA256SUMS 1,944 B；archive 1,555,492,294 B ≈1.448 GiB；release 503972127；25 资产共 1,555,494,238 B；package 61s / upload 267s / 全 run 449s；34/34 核对 PASS；已清理**；其 release 于 13:37:37Z 被清理，故 24 片本机全量下载/重组未完成（part-001 已下载核对、其余 404）——完整下载重组链路由 run3/run2 覆盖；默认 part_mib=1800 对 2.19GB 快照预计 1 片（archive 1.45GiB < 1800MiB，上传约 4–5 分钟）；**正式全量默认参数归档未执行**；以 ARCHIVE-WORKFLOW-NOTES §10.7/§13 为准）；**全部 UI 实机因桌面锁屏未执行（BLOCKED by lock screen）**。
- **未验证（如实）**：真实 Structure-1 **正式 main** 归档/Release/Actions/force push 端到端（仅 lead 批准；仅 `archive-e2e` 测试分支实测）；UI 实机因锁屏未执行；真实 Actions 失败清理/权限/大资产/超时/并发；ADOPT 真实失败回滚；`actions/checkout@v4` 未 pin；classic PAT 组合；`outcome` 无独立字段；`ArchiveCheckingScreen` 无倒计时；Block 屏无取消/重试（仅返回列表）；Mismatch 无 5 s；以上以最新报告为准，**不预先写通过**。