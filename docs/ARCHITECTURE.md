# RenderPulse v3.1.0 — Technical Architecture & Implementation

> 本文面向开发者与贡献者，说明 **RenderPulse v3.1.0** 的多版本/多加载器源码架构（覆盖 `1.19.2` / `1.20.1` / `1.21.1` / `1.21.11` 共 8 端）、单帧渲染管线调度顺序、全生态兼容防护机制，以及核心 GPU 优化子系统的实现原理。  
> This document describes RenderPulse's multi-loader repository layout, per-frame execution order, ecosystem compatibility guards, and the OpenGL/Mixin implementation behind its client-side rendering pipelines.

---

## 1. 设计目标与零副作用原则 / Design Principles

- **100% 纯客户端视觉管线优化**：所有优化模块仅运行于客户端渲染线程，绝不修改服务端逻辑、实体 AI、机器 Tick、流体/管道传输速率或掉落物拾取判定。
- **独立服务端安全隔离（Dedicated Server Safety）**：在所有 4 个 Forge / 1.20.1 NeoForge 目标中，所有客户端专用类、Lambda、按键与事件注册均抽离至 `com.renderpulse.client.RenderPulseClientInit`（仅在 `FMLEnvironment.dist == Dist.CLIENT` 时动态加载），`RenderPulseMod` 字节码零客户端类引用，并声明 `displayTest="IGNORE_ALL_VERSION"` 与 `clientSideOnly=true`，误放服务端 `mods/` 也不会崩服。
- **零硬依赖与自动冲突让权（Zero Hard Dependencies & Auto-Yield）**：[RenderPulseMixinPlugin](../shared/mc1201/src/main/java/com/renderpulse/mixin/RenderPulseMixinPlugin.java) 在加载期以 `ClassLoader.getResource(...)` 探测类路径，自动适配 Embeddium/Sodium、Iris 1.7&1.8 / Oculus 1.6&1.7、Xaero's Minimap，并在检测到 `VulkanMod`、`Gnetum`、`Exordium`、`Flerovium` 时主动跳过重叠 Mixin；运行期 [RenderPulsePlatform](../shared/common/src/main/java/com/renderpulse/platform/RenderPulsePlatform.java) 还会自动向 `GGTU`、`ResolutionControl(+)`、`Vivecraft`、`Immersive Portals` 让权。
- **驱动级自动熔断与状态卫生（Graceful Fallback & GL Hygiene）**：所有 OpenGL 4.3+ Compute / OpenGL 4.4 Persistent Mapping / FBO 管线均先检查能力位再查询驱动状态（避免 macOS GL 4.1 报 `GL_INVALID_ENUM`），严格保存/恢复 GL33 Sampler、Stencil、`GL_FRAMEBUFFER_SRGB`、`GL_DEPTH_STENCIL_TEXTURE_MODE`、经校验的 Image Unit 与 Indexed SSBO Range；异常时自动熔断回退至原版直通渲染。

---

## 2. 多版本多加载器源码架构 / Multi-Loader Architecture

仓库采用 **三层共享源码 + 七端轻量桥接** 结构，保持全部 7 个构建目标渲染核心同源：

| 目录层级 | 职责说明 |
| :--- | :--- |
| `shared/common/` | 加载器与版本无关核心：[RenderPulsePlatform](../shared/common/src/main/java/com/renderpulse/platform/RenderPulsePlatform.java)、[RenderPulseConfigData](../shared/common/src/main/java/com/renderpulse/config/RenderPulseConfigData.java)、[OculusCompat](../shared/common/src/main/java/com/renderpulse/client/OculusCompat.java)、[ModCompatRules](../shared/common/src/main/java/com/renderpulse/client/ModCompatRules.java)、[SableCompat](../shared/common/src/main/java/com/renderpulse/client/SableCompat.java)、[ImmersivePortalsCompat](../shared/common/src/main/java/com/renderpulse/client/ImmersivePortalsCompat.java)、[RenderPassContext](../shared/common/src/main/java/com/renderpulse/client/RenderPassContext.java)、[LightColorCache](../shared/common/src/main/java/com/renderpulse/client/LightColorCache.java)、[PersistentRingBuffer](../shared/common/src/main/java/com/renderpulse/client/gl/PersistentRingBuffer.java)、GLSL 着色器与 Profiler |
| `shared/mc1192/` | MC `1.19.2` 专属客户端管线与 Mixin（`com.mojang.math.Matrix4f`、`PoseStack`、`GuiComponent`、`Registry`、`popPush("destroyProgress")` 阶段锚点与 Oculus 1.6.x 适配） |
| `shared/mc1201/` | MC `1.20.1` 专属客户端管线与 Mixin（`org.joml.Matrix4f`、`GuiGraphics`、`BuiltInRegistries`、同时支持 Iris/Oculus 1.7+ 与 Legacy Oculus 1.6.x 阴影钩子） |
| `shared/mc1211/` | MC `1.21.1` 专属客户端管线与 Mixin（`DeltaTracker` 双签名、`DataComponents` 指纹、`FacingCameraMode.LOOKAT_XYZ` 粒子护盾、`Sodium 0.6+/0.8+` 与 Iris 1.7/1.8 `@Coerce` 适配） |
| `targets/<ver>-<loader>/` | 7 个独立构建工程（`1.19.2-forge`、`1.20.1-forge`、`1.20.1-neoforge`、`1.20.1-fabric`、`1.21.1-neoforge`、`1.21.1-fabric`、`1.21.1-forge`），负责服务端安全隔离入口、生命周期事件、配置桥接与命令注册 |

### 条件 Mixin 加载与让权（`RenderPulseMixinPlugin`）

`RenderPulseMixinPlugin` 在 `onLoad` 阶段探测类路径字节码资源：

- **`VulkanMod`**（`net/vulkanmod/VulkanMod.class`）→ 跳过全部 OpenGL 直调 Mixin，零冲突让权。
- **`Gnetum` / `Exordium`**（Forge / NeoForge / Fabric）→ 跳过 `ForgeGuiCacheMixin` / `GuiCacheMixin` / `GlStateManagerBlendMixin` / `XaeroWaypointsPassthroughMixin`，避免双重 HUD FBO 缓存冲突。
- **`Flerovium`** → 跳过 `SingleQuadParticleMixin` / `ForgeParticleRenderMixin` / `ParticleAccessor`，保留 BER VBO、阴影复用、Hi-Z 与 3D FSR。
- **渲染器与扩展按需注入**：
  - Embeddium / Sodium（`RenderSectionManager`、`DefaultChunkRenderer` / `RegionChunkRenderer`）→ `EmbeddiumChunkMixin` / `SodiumChunkMixin`、`EmbeddiumHiZMixin` / `SodiumHiZMixin`；
  - Iris / Oculus（`net/irisshaders/iris/shadows/ShadowRenderer` 与 1.19.2/1.20.1 Legacy `net/coderbot/iris/pipeline/ShadowRenderer`）→ `OculusShadowRendererMixin` / `OculusLegacyShadowRendererMixin`；
  - Xaero's Minimap（`xaero/common/events/ClientEvents`）→ `XaeroWaypointsPassthroughMixin`（使用显式 Mojmap/SRG 与 Fabric Intermediary 描述符 + `require = 0`）。

---

## 3. 单帧渲染调度时序 / Per-Frame Pipeline Order

```mermaid
flowchart TD
    subgraph S1["1. 3D World Entry (Priority 500)"]
        A["GameRendererUpscaleMixin: WorldUpscaler.beginWorldPass"]
    end

    subgraph S2["2. World Geometry & Culling"]
        B["Terrain Chunks & Lighting: Embeddium/Sodium Hi-Z + Pacer + LightColorCache"]
        C["Entities & BlockEntities: DenseEntityOptimizer + BerMeshCacheManager"]
        B --> C
    end

    subgraph S3["3. Post-BlockEntities GPU Stage"]
        D1["Opaque BER VBOs (BerMeshCacheManager)"]
        D2["Instanced Static BERs (InstancedBerRenderer)"]
        D3["Hi-Z 2.0 Compute Pyramid (512x512, 3-Slot Coherent SSBO)"]
        D4["Translucent BER VBOs & GPU Particles (PersistentRingBuffer)"]
        D1 --> D2 --> D3 --> D4
    end

    subgraph S4["4. 3D Upscale, 2D HUD & Frame Cleanup"]
        F["GameRendererUpscaleTailMixin (Priority 2000): FSR 1.0 EASU+RCAS + Depth Blit"]
        G["GpuHudCache: Offscreen HUD FBO + Xaero/YSM Live Passthrough"]
        H["GameRenderer.render RETURN: RenderPassContext.reset + ensureEnded Guards"]
        F --> G --> H
    end

    S1 --> S2 --> S3 --> S4
```

> - **多通道 / 传送门隔离**：[RenderPassContext](../shared/common/src/main/java/com/renderpulse/client/RenderPassContext.java) 追踪嵌套 `renderLevel` 深度并与 `ImmersivePortalsCompat` 联动，所有嵌套/传送门/自定义相机 FBO 通道均自动跳过主世界缓存与缩放，避免污染主帧状态。
> - **光影阴影通道**：Iris / Oculus 开启期间，`OculusShadowRendererMixin`（及 1.20.1 `OculusLegacyShadowRendererMixin`）通过 `ShadowBerCacheBridge` 复用主通道静态 BER VBO，并在 `EmbeddiumChunkMixin` / `SodiumChunkMixin` 中跳过阴影通道重复上传突发。

---

## 4. 核心子系统实现细节 / Core Subsystem Internals

### 4.1 零距离按区块合并 BER GPU VBO 缓存（`BerMeshCacheManager` & `ShadowBerCacheBridge`）

1. **跨 Tick 两帧顶点哈希分类（2-Frame Vertex Hashing + OpenGL Capture Shield）**：
   - 每个捕获到的 `BlockEntity` 先进入 `PROBE_1` 状态，记录顶点哈希、`BlockState`、光照、所属区块段与 `probeGameTime`；至少跨越 `2 ticks` 后再做二次采样比对（避免动画在同 tick 内误判为静态）。
   - 捕获期间开启 OpenGL 探测光栅屏蔽（`GL_RASTERIZER_DISCARD`）并检测第三方模组是否绕过 `MultiBufferSource` 直调 GL 绘制，一旦检测到自定义直绘立即标记 `BYPASS_UNSUPPORTED` 退回原版；切回 FBO 前主动 `activeShader.clear()` 保持状态干净。
   - **原点区块与即时失效**：移除旧版 `0L` 哨兵冲突（改用 `removed.state == State.STATIC_CACHED` 判断），在 `LevelRenderer.blockChanged` 与 `ClientPacketListener` 方块更新包处精准失效对应位置，修复原点区块 `(0..15, 0..15, 0..15)` 与储物抽屉状态刷新；切换光影包（A→B）或切换维度立即全量清空并重置 `ShadowBerCacheBridge` 错误标志。
2. **生态动态保护（`ModCompatRules` & `BerCullingHelper`）**：
   - 自动保护机械动力生态（Create / Create 6.0 `package_frogport` / 传送带 / 动态结构）、物理子世界（Valkyrien Skies 2 / Create: Aeronautics / Sable 地块）、GeckoLib 3 & 4、AzureLib、CelesTech、TACZ、拔刀剑、CarryOn 无方块实体的手持渲染，以及原版动态方块实体（旗帜、活塞、刷怪试炼/宝库、猪灵头、晃动陶罐、末地传送门/折跃门等）。
   - `BerCullingHelper` 严格校验 `be.isRemoved() || level.getBlockEntity(pos) != be` 与 `RenderShape != MODEL`，并跳过超出 `48m` 或默认单位包围盒的激进视锥裁剪。
3. **Shadow Pass 直接复用（`ShadowBerCacheBridge`）**：
   - `1.20.1` / `1.21.1` 使用 `@Coerce Object` 同时兼容 Iris 1.7 (`BufferSource`) 与 Iris 1.8 (`RenderBuffers`)；`1.20.1` 额外提供 Legacy Oculus 1.6.x 钩子；`1.19.2` 修正了将 `hasEntityFrustum` 误传为 `onlyLight` 的问题。
   - 阴影绘制前后完整保存/恢复 Shadow FBO、Viewport 与背面剔除状态（兼容 `shadow.culling = reversed`）。

### 4.2 OpenGL 4.3+ Compute Shader Hi-Z 2.0 遮挡剔除（`HiZOcclusionCuller`）

1. **512×512 十级保守最大深度金字塔（Mip 0..9）**：
   - `ensureResources()` 严格在任何 SSBO / Compute 查询前校验 `OpenGL43` 能力位，不满足（如 macOS OpenGL 4.1）时静默禁用且不产生 `GL_INVALID_ENUM`。
   - 拒绝多采样 FBO（`GL_SAMPLES > 1`），防止向 `sampler2D` 绑定 `GL_TEXTURE_2D_MULTISAMPLE`；构建前后完整保存/恢复 GL33 Sampler 0、`GL_TEXTURE_COMPARE_MODE`、`GL_DEPTH_STENCIL_TEXTURE_MODE`、经 `glIsTexture` 校验的 Image Unit `0/1` 以及 Indexed SSBO Range `0/1`。
2. **双槽无阻塞三缓冲 Coherent SSBO**：
   - 维护 `SLOTS = 3` 套环形槽位（单槽位 `MAX_OBJECTS = 12288`，地形区块段 `MAX_CHUNK_SUBMISSIONS = 8192`），每帧非阻塞轮询最近已完成槽位（优先 `slot-1`，深队列时回退 `slot-2`），零 CPU Stall；切维度或切换光影包（A→B）立即清空历史可见性。
3. **光影与光追/体素 GI 分级防闪保护**：
   - 相机位移与旋转阈值解耦；[OculusCompat](../shared/common/src/main/java/com/renderpulse/client/OculusCompat.java) 自动识别主流光追/体素 GI 光影（ITRP / Eclipse / Sundial / Rethinking Voxels / SEUS PTGI / Continuum RT / NostalgiaVX 等）并收紧转视角区块 Hi-Z 保护阈值与膨胀边距，防止暗光环境下边缘 1 帧漏光被时间累积 GI 放大。

### 4.3 仅限 3D 世界的离屏 AMD FSR 1.0 超分（`WorldUpscaler`）

1. **无感目标重定向与双优先级包裹**：
   - `GameRendererUpscaleMixin`（`priority = 500`）在 Iris/Oculus `renderLevel` 钩子之前启动 `WorldUpscaler.beginWorldPass()`，`GameRendererUpscaleTailMixin`（`priority = 2000`）在 Iris/Oculus 全部后处理与最终合成结束后再执行 `endWorldPass()`；`GameRenderer.render` `RETURN` 统一调用 `RenderPassContext.resetLevelRenderDepth()`、`WorldUpscaler.ensureEnded()` 与 `GpuHudCache.ensureEnded()` 兜底防黑屏。
   - 缩放分辨率按 `& ~7`（8 像素对齐，最小 `320×200`）创建 `worldTarget`，**绝不修改** `Window` 的 `framebufferWidth/Height` 与 `guiScaledWidth/Height`，2D HUD/字体始终 100% 原生锐利；遇到 VulkanMod / Vivecraft / Immersive Portals / GGTU / ResolutionControl / 自定义相机 FBO（Exposure / ReplayMod / SecurityCraft）或非光影 `FABULOUS` 透明链时自动退让。
2. **光影、天空隔离与深度对齐**：
   - `GameRendererSkyGuardMixin`（`priority = 500`）覆盖全部 5 个基础天空/位置着色器 getter，防止离屏天空渲染（如 Ars Nouveau `SkyTextureHandler`）被 Oculus `isSky()` 误劫持产生双太阳；
   - `VertexBufferUpscaleMixin` 与 `RenderTargetViewportMixin` 同步 `SCREEN_SIZE` 与缩放视口且绝不破坏阴影贴图视口；
   - 两遍 FSR 1.0（`EASU` + 含完整 `4.0 * mn4` 下界保护的 `RCAS`）完成后，通过 `glBlitFramebuffer(..., GL_DEPTH_BUFFER_BIT, GL_NEAREST)` 将缩放后的 3D 深度拷回主目标并还原 GL33 Sampler 0。

### 4.4 GPU 离屏 HUD 合成器（`GpuHudCache`）

- 将 2D HUD 渲染到透明 RGBA `TextureTarget`（自动对齐主目标 Stencil），中间帧以单次全屏三角形合成，并修正附魔流光 Alpha 计算，避免过曝或暗淡。
- **全状态指纹与驱动隔离**：指纹覆盖快捷栏、血量/护甲/饥饿/饱和度、状态效果、攻击冷却、坐骑跳跃与血量、准星指向、聊天消息（`ChatComponentAccessor`）、Boss 血条（`BossOverlayAccessor`）、副标题/行动栏/物品提示（`GuiHudAccessor`）以及主副手 NBT / `DataComponents`；合成前后严格隔离 `GL_FRAMEBUFFER_SRGB`、`GL_STENCIL_TEST`、`glStencilMask(0xFF)`、GL33 Sampler 0，并在切 FBO 前冲刷 `ImmediatelyFast` / `BufferSource` 批次；检测到 TACZ 持枪瞄具（`IGun.mainHandHoldGun`）时实时旁路。
- **动态层原生帧率透传**：通过 `YsmLiveHook`（`finally` 还原 Blend/Cull/Depth）与 `XaeroWaypointsPassthroughMixin`（1.21.1 支持 `DeltaTracker` + `float` 双重载）保持 YSM 纸娃娃与 Xaero 世界路径点原生帧率渲染；检测到 Gnetum / Exordium 时自动整模块让权。

### 4.5 零停顿环形显存、GPU 实例化与粒子（`PersistentRingBuffer`、`GpuParticleRenderer`、`InstancedBerRenderer`）

- **[PersistentRingBuffer](../shared/common/src/main/java/com/renderpulse/client/gl/PersistentRingBuffer.java)**：OpenGL 4.4 `glBufferStorage` 三槽位永久一致性映射，老旧驱动回退路径正确绑定当前写入 VBO（`getLastWriteBufferId()`）。
- **`GpuParticleRenderer`**：拦截 `SingleQuadParticle` 写入 `16 float/粒子` 并在 GPU 展开公告板四边形，带完整雾效 uniform、`0.00392f` 半透明裁切阈值、`GL_FUNC_ADD` 与 GL33 Sampler 0/1 恢复；`1.21.1` 增加 `FacingCameraMode.LOOKAT_XYZ` 护盾及每帧单次 `RING.beginFrame()/onFrameEnd()` 同步；光影开启或检测到 `Flerovium` 时自动让权。
- **`InstancedBerRenderer`**：针对原版静态白名单块实体批量实例化绘制，跳过自定义命名（CIT）与动态头颅/猪灵头，完整接入雾效 uniform、GL33 Sampler 恢复与 `isMainWorldDrawActive()` 视口检查。

### 4.6 无递归光照缓存、区块防抖上传与稠密实体去重

- **[LightColorCache](../shared/common/src/main/java/com/renderpulse/client/LightColorCache.java) & `LevelRendererLightMixin`**：改为 `HEAD` 查表 + `RETURN` 回填的非递归结构（避免重复触发其他模组在 `getLightColor` 上的 Mixin），并跳过 VS2 Shipyard 与 Sable 地块网格。
- **`EmbeddiumChunkMixin` / `SodiumChunkMixin` & `LevelRendererChunkMixin`**：非紧急区块更新按时间窗防抖合并，在 `allChanged`/`setLevel` 时清理延迟队列；`1.20.1`/`1.21.1` 通过反射 `MethodHandle` 安全读取上传队列，校验 `ChunkBuildOutput` 类型且在异常时绝不丢弃已出队的 `NativeBuffer`。
- **`DenseEntityOptimizer` & `EntityRenderDispatcherMixin`**：对 `0.75m³` 单元格内重叠掉落物/经验球与拥挤普通生物做纯视觉上限控制，严格保护玩家、近距生物、Boss、`entity.noCulling`、嵌套通道以及物理载具/骑乘者；非阴影通道距离严格相对当前相机计算。

---

## 5. 内置遥测与自检工具 / Telemetry & Verification

- `/renderpulse diag`（`RenderPulseDiagnostics`）：支持 2 秒按需采样，输出 BER 静态/动画/跳过分类、Hi-Z 物体与地形剔除率、HUD 跳过率、粒子/区块平滑统计及 CPU/GPU 瓶颈诊断结论，并保存 JSON 至 `renderpulse-benchmarks/`。
- `/renderpulse bench [seconds]`（`RenderPulseBenchmark`）：原地自动执行 `OFF → BALANCED → ULTRA` 三阶段对照测试，记录 Avg FPS、`1% Low FPS`、`P99 Frametime` 与各子系统耗时，并通过 `RenderPulseConfigData.Snapshot` 在结束或退服时原子回滚配置。
- **配置热重载线程安全**：所有 Forge/NeoForge `ModConfigEvent.Reloading` 均经 `RenderSystem.recordRenderCall(...)` 投递回渲染线程执行缓存失效，杜绝多线程 GL 竞争。
