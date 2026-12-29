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
