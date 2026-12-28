# Changelog

## [3.1.5] - 2026-12-28

### Critical Crash Fix (Flerovium / VulkanMod) & MC 1.21.1 BER Hot-Path Optimization (All 8 Targets)
- **Fixed `IllegalClassLoadError: ParticleAccessor` Crash with Flerovium & VulkanMod (`mc1192`, `mc1201`, `mc1211`, `mc12111` — All 8 Targets, Issue #8 / PR #10)**:
  - When **Flerovium** (`externalParticleRendererPresent`) or **VulkanMod** (`vulkanModPresent`) was installed, `RenderPulseMixinPlugin#shouldApplyMixin` previously skipped `ParticleAccessor` while still applying `ParticleEngineMixin`, leaving `ParticleAccessor` non-loadable in `renderpulse.mixins.json` and crashing on the first spawned particle (`ParticleEngine#add`).
  - Updated `RenderPulseMixinPlugin` across all 4 MC trees to keep the pure `@Accessor`/`@Invoker` interface `ParticleAccessor` always loadable (zero OpenGL calls or method hooks) and to cleanly skip `ParticleEngineMixin` when Flerovium is present (matching the RuOK guard).
  - Reordered `ParticleEngineMixin#renderpulse$onAddParticle` across all 4 MC trees so `masterEnabled`, `enableParticleThinning`, and `getExternalParticleRendererMod()` short-circuit before `instanceof NoRenderParticle` / `instanceof ParticleAccessor`.
  - Thanks to **@jiuduyang-Color** for the detailed crash report and bytecode diagnosis (`#8`)!
- **Eliminated Redundant Main-World Checks & AABB Lookups on MC 1.21.1 BER Hot Path (`shared/mc1211` — `1.21.1` NeoForge / Forge / Fabric, PR #7)**:
  - Deduplicated up to 5 repeated `BerCullingHelper.isNonMainWorldBlockEntity(...)` calls (plus the duplicate `lvl.getBlockEntity(pos)` check in `BerMeshCacheManager`) per BlockEntity per frame in `BlockEntityRenderDispatcherMixin#setupAndRender` via new `mainWorldVerified` overloads (preserving all existing public signatures).
  - Reused the render bounding box (`AABB`) already computed during `BerCullingHelper.evaluateMainWorld(...)` for subsequent Hi-Z occlusion submission via a cleared zero-allocation 1-element `ThreadLocal<AABB[]>` slot.
  - Thanks to **@rianfalltwilight-lab** for the clean performance PR (`#7`)!

## [3.1.4] - 2026-12-09

### RuOK (`ruokmod`) Particle Compatibility & Particle Mixin Hardening (All 8 Targets)
- **Fixed Particle Call Conflict with RuOK (`ruokmod`) on `1.21.1 NeoForge` (and All 8 Targets)**:
  - Bytecode inspection of merged `ParticleEngine.class` alongside **RuOK 1.7.2fix / 1.7.4** revealed three direct particle pipeline collisions:
    1. RuOK's `ParticleManagerMixin` cancels `ParticleEngine.tick()` at `HEAD` when async particle mode (`ParticlePerformance = true`) is enabled, bypassing RenderPulse's `renderpulse$onTickHead` and permanently jamming `renderpulse$cellCounts` so subsequent particles are blocked.
    2. Both mods simultaneously inject `@Inject(method = "add(Particle)V", at = @At("HEAD"), cancellable = true)` (with RuOK also wrapping/redirecting `createParticle`'s `add` call).
    3. RuOK's background `ForkJoinPool` particle ticking (`ParticleAsyncManager` / `ParticleTaskManager`) and `BlockDustParticleMixin` (`FastLightCache`) run concurrently with RenderPulse's `SingleQuadParticleMixin` / `GpuParticleRenderer`.
  - Added automatic RuOK detection (`ruokmod` / `ruok` in `RenderPulsePlatform.getExternalParticleRendererMod()` and `team/teampotato/ruok/RuOKMod.class`, `ruok.mixins.json`, `RuOK.mixins.json`, `RuOK.common.mixins.json` in `RenderPulseMixinPlugin` across all 4 MC trees `mc1192`, `mc1201`, `mc1211`, `mc12111`): when RuOK is installed, RenderPulse skips all 5 particle mixins (`ParticleEngineMixin`, `NeoForgeParticleRenderMixin`, `ForgeParticleRenderMixin`, `SingleQuadParticleMixin`, `ParticleAccessor`) at Mixin load time — zero bytecode touches on `ParticleEngine` / `Particle` / `SingleQuadParticle` — while keeping BER VBO Cache, Shadow Pass Reuse, Hi-Z 2.0, HUD Cache, FSR 1.0, Entity, and Chunk pipelines 100% active.
  - Updated `RenderPulseHud` and `/renderpulse diag` across all 8 targets to explicitly display `YIELD(ruokmod)` / `YIELD(flerovium)` when yielding particles to an external particle optimizer.
- **Universal Particle Mixin Resilience (All 8 Targets)**:
  - Hardened `ParticleEngineMixin` across `mc1192`, `mc1201`, `mc1211`, and `mc12111` with a tick-boundary fallback reset (`level.getGameTime()` + 50ms / 8192-entry cap) inside `renderpulse$onAddParticle`, preventing permanent cell-counter lockout even if any unknown third-party mod cancels `ParticleEngine.tick()` at `HEAD`.
  - Added `require = 0` to `NeoForgeParticleRenderMixin` (`1.21.1-neoforge`) and all 4 `ForgeParticleRenderMixin` targets (`1.19.2-forge`, `1.20.1-forge`, `1.20.1-neoforge`, `1.21.1-forge`).
  - Added render-thread guards to `GpuParticleRenderer` across all 4 MC trees so off-thread particle ticks can never touch particle batch arrays or OpenGL state.

## [3.1.3] - 2026-12-08

### Shader Hi-Z Compatibility, Fabric Multi-Block BER Bounds & Connected-Pipe Cache Refresh (All 8 Targets)
- **Fixed Flickering / Permanently Missing Chests & Distant Terrain Under TAAU / World Curvature Shaders (e.g. `Photon` / `Photon-GAMS` on `1.20.1 Fabric`, All 8 Targets)**:
  - Shader packs with internal **TAAU** (`taau_render_scale < 1.0`, e.g., Photon / Photon-GAMS Potato profile or user-enabled TAAU, Bliss, Solas, Kappa, etc.) pack rendered geometry depth into the bottom-left sub-rectangle of `depthtex0` while keeping native FBO dimensions, causing unscaled Hi-Z queries to read shifted depths of nearby walls/ceilings and cull unoccluded chests and distant terrain; **World Curvature** bends vertex positions away from flat AABBs.
  - Added dual-layer automatic protection across all 8 targets (`OculusCompat`, `HiZShaders`, `HiZOcclusionCuller`, `HiZGlBackend`, `RenderPulseDiagnostics`):
    - **Layer 1 (Instant Iris/Oculus Pack Option Inspection)**: Tracks live `ShaderPack` instance identity (`OculusCompat.getCurrentPackToken()`, so in-pack option edits also invalidate Hi-Z & BER VBO caches immediately) and inspects active pack options for `TAAU` / internal render-scale / `WORLD_CURVATURE` / vertex-distortion modes (excluding unrelated sub-pass options such as `CLOUDS_TEMPORAL_UPSCALING` or `VL_RENDER_SCALE`).
    - **Layer 2 (Zero-Stall GPU Sub-Rect Depth Probe)**: Adds a lightweight 1-thread depth-bounds check inside `HiZShaders.OCCLUSION_COMP` writing to an extra coherent SSBO metadata slot; any shader pack rendering depth into a scaled sub-rectangle automatically yields Hi-Z within 1–3 frames without hardcoding pack names.
- **Fixed Fabric Double Chest & Bed Disappearing Near Walls/Pillars (`mc1192`, `mc1201`, `mc1211`, `mc12111`)**:
  - Vanilla `ChestRenderer` draws the entire `2×1×1` double chest from `ChestType.LEFT` (and `BedRenderer` from `BedPart.HEAD`), whereas Fabric lacks Forge's expanded `BlockEntity.getRenderBoundingBox()`, causing `BerCullingHelper` to test only the `1×1×1` `LEFT` half in Hi-Z and `CachedBerSection` frustum bounds.
  - Added `expandMultiBlockBounds` using `ChestBlock.getConnectedDirection` and `BedBlock.getConnectedDirection` (plus opening `ShulkerBoxBlockEntity` inflation) across all 4 MC source trees.
- **Hardened Hi-Z Anti-Flicker Guards & Connected BER Cache Invalidation (All 8 Targets)**:
  - Upgraded BER & Entity Hi-Z culling to require a **2-frame consecutive occlusion streak** (and 2-frame streak for all chunk distances under active shaders), expanded near-field BER exemption to `4m` (`3m` for entities), tightened camera rotation/translation thresholds under shaders, and added a `±1` Hi-Z texel UV margin in `OCCLUSION_COMP` to absorb sub-pixel TAA jitter.
  - Upgraded `LevelRendererChunkMixin.blockChanged` and `ClientPacketListenerMixin` (`mc1192`, `mc1201`, `mc1211`) to call zero-allocation `BerMeshCacheManager.invalidatePosAndNeighbors(pos)`, immediately refreshing neighboring cached Mekanism cable/pipe inner cores and newly paired double chests; added Mekanism logistical transporters (`mekanism:*_logistical_transporter`, `restrictive_transporter`, `diversion_transporter`) to `ModCompatRules.DYNAMIC_ECOSYSTEM_ID_PREFIXES` so moving items never freeze in static VBOs.

## [3.1.2] - 2026-12-08

### Visual & Compatibility Fixes — CozyUI Crosshair Black Box & Building Wands / Building Gadgets Incomplete Block Rendering (All 8 Targets)
- **Fixed Crosshair Black Box Under GPU HUD Cache (`mc1192`, `mc1201`, `mc1211` — all 7 HUD-cache targets)**:
  - Vanilla `Gui.renderCrosshair` renders with color-inversion blending (`ONE_MINUS_DST_COLOR / ONE_MINUS_SRC_COLOR, alpha: ONE / ZERO`). Resource packs such as **CozyUI** store an opaque-black `(0,0,0,255)` background around the crosshair sprite, which is transparent when blended directly onto the 3D scene but stamped `(0,0,0,1.0)` solid black into `GpuHudCache`'s cleared offscreen FBO.
  - Added **Live Crosshair Passthrough** (`GuiCrosshairMixin` at priority `2000` + `GuiHudAccessor` `@Invoker("renderCrosshair")` + `GpuHudCache.renderCrosshairLive`): skips crosshair during offscreen HUD capture and draws it live directly onto the main target after HUD compositing, restoring true 3D color-inversion blending, smooth attack cooldown rendering, and zero black box while respecting crosshair-hiding mods.
  - Added `ONE_MINUS_DST_COLOR / ONE_MINUS_SRC_COLOR` alpha preservation in `GlStateManagerBlendMixin` as a fallback safety net for third-party inverted HUD overlays, and included camera perspective (`getCameraType()`) in HUD cache fingerprinting.
- **Fixed Incomplete / Missing Block Rendering with Building Wands & Building Gadgets (`mc1192`, `mc1201`, `mc1211`, `mc12111` — all 8 targets including `1.21.11-fabric`)**:
  - **Nearby Player Exemption (`cheb <= 3` sections / ~48–64 blocks)**: `EmbeddiumChunkMixin`, `SodiumChunkMixin`, and `LevelRendererChunkMixin` now never coalesce chunk rebuilds near the player, guaranteeing 0ms immediate updates for Building Wands, Building Gadgets, Effortless Building, and hand-building.
  - **Distant Coalescing Hardening**: Raised coalescing threshold to sustained bursts (`>= 4` rebuilds within `250ms`), added `mc.isSameThread()` guards, explicitly invoked Embeddium/Sodium `ClonedChunkSectionCache.invalidate(x, y, z)` before any deferred cancel (preventing neighbor sections from meshing stale snapshots), verified that the deferred flush hook is active before allowing any cancel (supporting both `updateChunks(Z)V` and `updateChunks()V` to prevent orphaned sections on any Embeddium/Rubidium/Sodium build), and increased deferred drain budget + capped heavy-frame flush threshold.
  - **Hi-Z Section Streak Invalidation**: Added `HiZOcclusionCuller.invalidateChunkSection(x, y, z)` on chunk dirty/rebuild across all 8 targets so newly placed blocks are never occluded by previous-frame Hi-Z chunk streaks.
  - **Building Mod BER Whitelist (`ModCompatRules`)**: Added `buildinggadgets:`, `buildinggadgets2:`, `constructionwand:`, `buildingwands:`, and `effortlessbuilding:` to dynamic ecosystem / never-cull lists so animated placement BlockEntities are never culled or frozen by BER caching.

## [3.1.1] - 2026-12-07

### Critical Hotfix — Firework Explosion & Modded Particle NPE Crash (All 8 Targets, Issue #6)
- **Fixed `NullPointerException` in `FireworkParticles$Starter` and Third-Party Particle Callers (`mc1192`, `mc1201`, `mc1211`, `mc12111` `ParticleEngineMixin`)**:
  - Previously, spatial particle thinning intercepted `ParticleEngine.createParticle(...)` at `HEAD` and returned `null` when a 2×2×2 cell exceeded `particleMaxPerCell` or `particleMaxDistance`. Vanilla callers such as `FireworkParticles$Starter` (and `FLASH` / modded particle spawners) assume a non-null `Particle` return and immediately invoke `.setTrail(...)` / `.setColor(...)`, causing a client crash (e.g., Hero of the Village celebratory fireworks exploding >20 blocks away, reported in `#6`).
  - Moved spatial particle thinning from `ParticleEngine.createParticle(...)` to **`ParticleEngine.add(Particle)`** across all 8 targets (`1.19.2`, `1.20.1`, `1.21.1`, `1.21.11`), preserving `createParticle`'s non-null return contract while still preventing thinned particles from entering the tick/render queue.
  - Added exemptions for `NoRenderParticle` controllers (such as `FireworkParticles$Starter`, `TrackingEmitter`, and explosion seeds), plus main-thread (`isSameThread()`) and finite-coordinate safety guards.
- **CI Hardening (`.github/workflows/build.yml`)**:
  - Added `max-parallel: 3` and exponential backoff retries (`25s` / `50s`) to prevent transient Maven Central `HTTP 429 Too Many Requests` failures during multi-target GitHub Actions releases.

## [3.1.0] - 2026-12-07

### New Official Target — Minecraft 1.21.11 (Fabric, 8 Targets Full Coverage)
- **Added Native MC `1.21.11` Fabric Target (`targets/1.21.11-fabric` + `shared/mc12111`)**:
  - **OpenGL 3.3 Core + ARB Extension Hi-Z 2.0 Compute Culler (`512×512`)**: Adapted `HiZGlBackend` to support MC 1.21.11's strict OpenGL 3.3 Core forward-compatible context via `GL_ARB_compute_shader`, `GL_ARB_shader_storage_buffer_object`, `GL_ARB_shader_image_load_store`, `GL_ARB_texture_storage`, and `GL_ARB_buffer_storage` (with `#version 330 core` ARB fallback and zero GL errors verified live on `3.3.0 NVIDIA 610.88`, culling 51.4% of wall-occluded entities).
  - **3D-Only Offscreen AMD FSR 1.0 Upscaler (`EASU + RCAS`, default `OFF`)**: Redirects `Minecraft.getMainRenderTarget()` to a scaled `TextureTarget` strictly inside `GameRenderer.renderLevel`, upscaling + sharpening to native resolution and blitting depth back before `GuiRenderer` so 2D HUD, chat, fonts, and overlays stay 100% native.
  - **GPU Instanced Particles (`glDrawArraysInstanced` + `PersistentRingBuffer`)**: Intercepts standard billboard `SingleQuadParticle.extract(...)` without CPU quad expansion and draws opaque + translucent batches at `WorldRenderEvents.END_MAIN`, yielding cleanly to Iris shaders and Flerovium.
  - **Technical / Skyblock & Modded Fabric Pipelines**: Zero-distance dense drop/XP/crammed-mob visual deduplication (`DenseEntityOptimizer`, respecting modded `EntityRenderer.affectedByCulling` / `getBoundingBoxForCulling`), smart BER extraction/shadow/Hi-Z culling (protecting Litematica/MaLiLib previews, CarryOn, Sable/VS2, and no-model storage blocks), burst-aware chunk rebuild coalescing, spatial particle thinning, and per-tick `LightColorCache`.
  - **Full Ecosystem Compatibility on 1.21.11**: Bytecode-verified against **Sodium `0.8.14+mc1.21.11`** (`RenderSectionManager` byte-budget upload pacer & `DefaultChunkRenderer` terrain Hi-Z), smart automatic role-splitting when **EntityCulling** is installed (yielding duplicate entity/BER checks while keeping Sodium terrain Hi-Z, dense entity dedup, and chunk pacing active), and companion recognition for **Iris, Lithium, Litematica, MiniHUD, Tweakeroo, Carpet, Better Block Entities (BBE), ImmediatelyFast, FerriteCore, C2ME, ScalableLux, Flerovium, and VulkanMod**.
  - **Cross-Version `shared/common` Cleanup**: Removed direct `ResourceLocation` and `GlStateManager` imports from `RenderPulseProfiler`, `LightColorCache`, and `PersistentRingBuffer` so all 8 targets (`1.19.2`, `1.20.1`, `1.21.1`, `1.21.11`) compile cleanly from the same shared core.

## [3.0.8] - 2026-12-06

### Critical Hotfix — Sodium / Embeddium World-Join Crash (`NoClassDefFoundError: SodiumChunkMixin is invalid`)
- **Fixed `MethodHandle.invoke` Signature-Polymorphic Descriptor Leak in Mixins (`mc1211/SodiumChunkMixin`, `mc1201/EmbeddiumChunkMixin`)**:
  - Cast the receiver to `(Object) this` when invoking `brGetter.invoke((Object) this)` so `javac` emits `(Ljava/lang/Object;)Ljava/lang/Object;` instead of baking the non-loadable Mixin class type (`Lcom/renderpulse/mixin/SodiumChunkMixin;` / `Lcom/renderpulse/mixin/EmbeddiumChunkMixin;`) into the merged `RenderSectionManager` constant pool.
  - Fixes the `java.lang.NoClassDefFoundError: com.renderpulse.mixin.SodiumChunkMixin is invalid` crash on world join introduced in `v3.0.5` across MC 1.21.1 (Sodium 0.6 & 0.8) and eliminates the matching latent descriptor hazard on MC 1.20.1 (Embeddium).
  - Huge thanks to **@Experienced-Butter** for the bytecode-level diagnosis (`#3`) and PR (`#4`)!

## [3.0.7] - 2026-12-05

### Pre-Release Ecosystem Compatibility Overhaul (10 P0 + 12 P1 + P2 Fixes Across All 7 Targets)

#### Critical Stability, Dedicated Server Safety & Mod Compatibility Fixes (P0)
- **Dedicated Server Safety (`1.19.2-forge`, `1.20.1-forge`, `1.20.1-neoforge`, `1.21.1-forge`)**:
  - Extracted all client-only registrations, fields, and lambdas out of `RenderPulseMod` into `com.renderpulse.client.RenderPulseClientInit` (loaded strictly inside `FMLEnvironment.dist == Dist.CLIENT`) and added `displayTest="IGNORE_ALL_VERSION"` + `clientSideOnly=true` across Forge `mods.toml`, preventing `NoClassDefFoundError` if a JAR is dropped onto a dedicated server.
- **Iris 1.7.x / 1.8.x & Legacy Oculus 1.6.x Shadow Compatibility (`mc1201`, `mc1211`, `mc1192`)**:
  - Changed parameter 0 of `OculusShadowRendererMixin.renderBlockEntities` (`mc1201`/`mc1211`) to `@Coerce Object`, preventing startup `InvalidInjectionException` across Iris 1.7 (`BufferSource`) and Iris 1.8 (`RenderBuffers`).
  - Added optional `OculusLegacyShadowRendererMixin` on `1.20.1` for Oculus/Iris 1.6.x (`net.coderbot.iris.pipeline.ShadowRenderer`), and fixed 1.19.2 Oculus 1.6.x passing `hasEntityFrustum` as `onlyLight` (restoring 1.19.2 shadow-pass BER VBO cache hits!).
- **Xaero 1.21.1 / 25.x Signature Drift Protection (`XaeroWaypointsPassthroughMixin`, `GpuHudCache`)**:
  - Switched `XaeroWaypointsPassthroughMixin` to explicit descriptors (both Mojmap/SRG and Fabric Intermediary, `require = 0`) and added full `DeltaTracker` + `float` dual-signature support on `1.21.1`.
- **Anti-Blackscreen HUD Guard & GL33 Sampler / Stencil Isolation (`GpuHudCache`, `WorldUpscaler`, `HiZOcclusionCuller`, `InstancedBerRenderer`, `GpuParticleRenderer`)**:
  - Added `GpuHudCache.ensureEnded()` in `GameRendererUpscaleMixin` `render` `RETURN` so external mods cancelling `Gui.render` can never trap the frame on `hudTarget`.
  - Saved/unbound/restored OpenGL 3.3 Sampler Objects (`GL33.glBindSampler`) across all GPU passes, isolated `GL_STENCIL_TEST` + `glStencilMask(0xFF)` in `GpuHudCache`, and preserved `prevActiveTex` / `prevTex0` / `prevProgram` (fixing ModernUI black HUDs, TACZ scope stencil clipping, and Hi-Z sampler corruption).
- **VulkanMod Auto-Bypass & macOS / OpenGL < 4.3 Safety**:
  - Detected `vulkanmod` in `RenderPulseMixinPlugin` & runtime to cleanly disable all direct-GL mixins and pipelines; moved `GL.getCapabilities().OpenGL43` check ahead of any SSBO queries in `HiZOcclusionCuller` to eliminate `GL_INVALID_ENUM` on macOS / OpenGL 4.1 GPUs.
- **Nested `renderLevel` & Camera/VR FBO Isolation + 3D FSR Depth Blit (`RenderPassContext`, `ImmersivePortalsCompat`, `WorldUpscaler`)**:
  - Added `RenderPassContext` depth tracking + `ImmersivePortalsCompat` (`PortalRendering.isRendering()`) + `vivecraft` & `resolutioncontrol` / `resolutioncontrolplus` auto-yield; guarded `WorldUpscaler` against custom camera/replay FBOs (Exposure, ReplayMod, SecurityCraft), aligned scaled dimensions to 8px (`& ~7`), split `GameRendererUpscaleTailMixin` (`priority = 2000`) to avoid Iris color-space races, and blitted `GL_DEPTH_BUFFER_BIT` back into `mainTarget`.
- **Fixed Origin Chunk `(0..15, 0..15, 0..15)` Ghost Block Entities & CarryOn/Preview BER Protection**:
  - Replaced `removed.sectionKey != 0L` with `removed.state == State.STATIC_CACHED` in `BerMeshCacheManager.invalidatePos` (fixing `SectionPos.asLong(0,0,0) == 0L` collision).
  - Hardened `BerCullingHelper.isNonMainWorldBlockEntity` with `be.isRemoved() || mc.level.getBlockEntity(pos) != be` so CarryOn carried chests, Litematica/Building Gadgets/Patchouli previews, and BEWLR item renders are never culled or cached.
- **Thread-Safe Config Reload & `EmbeddiumChunkMixin` / `SodiumChunkMixin` NativeBuffer Leak Fix**:
  - Queued `ModConfigEvent.Reloading` onto the render thread via `RenderSystem.recordRenderCall(...)` across all 5 Forge/NeoForge targets, invalidating all caches safely.
  - Added `ChunkBuildOutput.isInstance` guard in `mc1201/EmbeddiumChunkMixin` and preserved already-polled `NativeBuffer` batches on exception across `mc1201`/`mc1211`.

#### Popular Mod, Shader & Rendering Quality Fixes (P1 + P2)
- **GeckoLib 3 (1.19.2), TACZ, SlashBlade & Create 6.0 Coverage**: Added `software.bernie.geckolib3.`, `tacz:` / `com.tacz.`, `slashblade:` / `mods.flammpfeil.slashblade.`, `create:package_frogport`, `minecraft:end_portal`, `minecraft:end_gateway`, and `minecraft:piston` rules; added live TACZ gun-holding HUD cache bypass (`IGun.mainHandHoldGun`).
- **Accurate BER, Entity & Hi-Z Culling**: Respected `entity.noCulling`, skipped Hi-Z on `shouldRenderOffScreen` BERs, protected `RenderShape.INVISIBLE` non-model BERs, avoided shrinking >48m / default-unit boxes, and used camera-local coordinates for non-shadow entity distances.
- **Faster BER Updates & High-FPS Probe Accuracy**: Required `>= 2` game ticks for `PROBE_1 -> STATIC_CACHED` (preventing 120+ FPS false freezes), hooked `LevelRenderer.blockChanged` for instant drawer/Mekanism/AE2/IE display refreshes, fixed `captureBlockEntity` shader-clear before FBO restore order, added `Banner` / `PiglinHead` / `Brushable` / `TrialSpawner` / `Vault` / wobbling `DecoratedPot` dynamic guards, and invalidated BER/Hi-Z caches immediately on shader-pack A → B or dimension switches.
- **HUD, Particle, Shadow & Lighting Polish**:
  - Fixed `GpuHudCache` 60 FPS `deferSlowFrame` throttling state changes, flushed `GuiGraphics`/`BufferSource` before FBO switches (ImmediatelyFast `hud_batching`), fixed `COMPOSITE_FRAG` darkening semi-transparent enchantment glints, enriched HUD fingerprint (armor, saturation, active effects, boss bars via `BossOverlayAccessor`, actionbar/title/highlight via `GuiHudAccessor`, attack cooldown, mount jump/HP, item NBT/`DataComponents`), and restored GL blend/cull/depth in YSM live hooks.
  - Lowered translucent GPU particle alpha cutoff from `0.1f` to `0.00392f`, enforced `GL_FUNC_ADD`, advanced `1.21.1` particle ring buffer once per frame, saved/restored shadow viewport in `ShadowBerCacheBridge`, added `getPositionColorTexShader` to `mc1192`/`mc1201` `GameRendererSkyGuardMixin`, always saved validated Hi-Z Image Units 0/1 + `GL_DEPTH_STENCIL_TEXTURE_MODE` + rejected MSAA depth FBOs, skipped CIT custom-named chests in `InstancedBerRenderer`, detected `exordium.fabric.mixins.json`, added `continuum rt`/`nostalgiavx` path-tracing tokens, cleared deferred chunk queues on `setLevel`/`allChanged`, and refactored `LightColorCache` to non-recursive `HEAD`/`RETURN` with `SableCompat.isInPlotGrid`.

## [3.0.6] - 2026-12-05

### Compute / Path-Tracing Shader & Optimization Mod Compatibility Hardening (All 7 Targets)
- **Preserved OpenGL Image Units `0` & `1` in `HiZOcclusionCuller.buildHiZPyramid()`**:
  - When Iris/Oculus shaders are active, queries and restores `GL_IMAGE_BINDING_NAME / LEVEL / LAYERED / LAYER / ACCESS / FORMAT` on image units `0` and `1` (zero overhead when shaders are off) instead of unconditionally unbinding to `0`, preventing state clobbering on compute-heavy shader packs (e.g., **Eclipse**, **IterationRP / ITRP**, **Bliss**).
- **Tiered Camera-Rotation Anti-Flash Guard for Shaders & Path-Tracing / Voxel-GI Packs (`OculusCompat`, `HiZOcclusionCuller`)**:
  - Added `OculusCompat.getCurrentShaderPackName()` and zero-allocation `isPathTracingOrVoxelGiShader()` detection (covering `IterationRP / ITRP`, `Eclipse`, `Sundial`, `SEUS PTGI`, `Rethinking Voxels`, etc.).
  - Keeps 100% full Hi-Z speed when stationary or without shaders, gently tightens Chunk Hi-Z rotation thresholds under standard shaders (`dot >= 0.985`), and applies strict rotation + 2-frame streak + conservative AABB inflation (`dot >= 0.9965`, `reqStreak = 2`, `0.85..1.75m`) under path-tracing/voxel-GI shaders to prevent 1-frame viewport-edge sky-radiance flashes when turning the camera in dark rooms.
- **Native `Flerovium` Auto-Yield (`RenderPulsePlatform`, `RenderPulseMixinPlugin`, `GpuParticleRenderer`)**:
  - Automatically detects **Flerovium** (`flerovium`) at both Mixin-plugin load time and runtime, cleanly yielding only the overlapping GPU particle batcher (`SingleQuadParticleMixin` / `ForgeParticleRenderMixin` / `NeoForgeParticleRenderMixin`) while keeping BER GPU VBO Cache, Shadow Pass VBO Reuse, Hi-Z Occlusion, Entity Deduplication, Chunk Pacing, and 3D FSR 1.0 fully active.
- **Documentation & Tooltips**:
  - Updated `F6` Hi-Z tooltips (`zh_cn` / `en_us`) and `README.md` with clear CPU-vs-GPU bottleneck expectations, optimization-mod compatibility matrix (Gnetum/Exordium/GGTU/Flerovium/EntityCulling/ModernUI), and path-tracing shader guidance.

## [3.0.5] - 2026-12-05

### Deep Full-Codebase Audit Release (28 Fixes Across All 7 Targets: 9 P0 + 11 P1 + 8 P2)

#### Critical Correctness, Cross-Loader & Shader Fixes (P0)
- **Fixed AMD FSR 1.0 RCAS Contrast Math (`WorldUpscalerShaders`)**: Fixed missing `4.0 * mn4` factor in the lower contrast bound (`min(4.0 * mn4, ...)`) so dark details no longer over-sharpen or ring at 85%/75%/67% scale.
- **Fixed Persistent Ring Buffer Non-Persistent Fallback (`PersistentRingBuffer`, `InstancedBerRenderer`, `GpuParticleRenderer`)**: Added `getLastWriteBufferId()` and bound the actual written VBO in both instanced BER and GPU particle draws so OpenGL <4.4 / ARB-less GPUs no longer draw an empty buffer.
- **Fixed Fabric Intermediary Compatibility Across Subsystems**:
  - Updated `SableCompat` to match compiled `Level.class` / `BlockEntity.class` / `Entity.class` (remapped automatically by Loom to Intermediary `class_1937` / `class_2586` / `class_1297`), fixing Create: Aeronautics + Sable airship bypass on Fabric.
  - Updated `OculusShadowRendererMixin` (`1.20.1-fabric` / `1.21.1-fabric`) and `XaeroWaypointsPassthroughMixin` (all 7 targets) to use descriptor-free method targets (`renderBlockEntities`, `handleRenderGameOverlayEventPre`) so Iris shadow VBO reuse and Xaero waypoint passthrough activate cleanly on Fabric as well as Forge/NeoForge.
  - Unified Fabric translucent cached BER injection (`FabricLevelStageMixin`) to `@At(value = "INVOKE_STRING", target = "Lnet/minecraft/util/profiling/ProfilerFiller;popPush(Ljava/lang/String;)V", args = "ldc=string")` and Forge/NeoForge targets to `AFTER_TRANSLUCENT_BLOCKS` so translucent BERs render inside Iris/Oculus's translucent pass across all 7 targets.
- **Fixed Hi-Z 2.0 Pipeline Race & Stale Occlusion (`HiZOcclusionCuller`, `WorldUpscaler`)**:
  - Switched Hi-Z SSBO readback to non-stalling dual-slot fence polling (preventing full GPU pipeline stalls on fast cameras) and decoupled motion-guard thresholds from the last harvested camera pose.
  - Added live `GL_TEXTURE_COMPARE_MODE` probing, per-frame active FBO + Iris depth version (`WorldUpscaler.getIrisDepthVersion`) + `glIsTexture` validation, indexed SSBO range save/restore (`glGetInteger64i` + `glBindBufferRange`), and immediate visibility reset on OFF toggle / cache invalidation.
- **Fixed `EmbeddiumChunkMixin` / `SodiumChunkMixin` & `1.21.1-forge` HUD Mixin Safety**:
  - Replaced rigid `@Shadow buildResults` on `mc1201`/`mc1211` with safe reflection `MethodHandle` lookup + automatic fallback, preventing crashes on newer Sodium/Embeddium forks.
  - Changed `1.21.1-forge` `ForgeHudOverlayMixin` from `@At("RETURN")` to `@At("TAIL")` so `GpuHudCache.endHudPass()` is never invoked mid-method on early returns.
- **Fixed `GpuHudCache` Missing GL Hygiene on MC 1.20.1 / 1.21.1 & Chat/Tab Staleness**:
  - Synced all `1.19.2` GL state guards (`ShaderInstance.clear()`, live `GL_FRAMEBUFFER_SRGB` query, `GL_FUNC_ADD` blend equation, scissor disable, Xaero live GL sanitization) into `mc1201` and `mc1211`.
  - Added `ChatComponentAccessor` across all 7 targets so new chat lines and Tab player-list (`keyPlayerList.isDown()`) immediately invalidate the cached HUD frame.

#### Create, Aeronautics, GPU Instancing, Particles & GL State Fixes (P1)
- **Broadened Create Ecosystem & Subworld Protection (`ModCompatRules`, `BerCullingHelper`, `EntityRenderDispatcherMixin`, `DenseEntityOptimizer`, `ParticleEngineMixin`)**:
  - Added `com.simibubi.create.`, `net.createmod.`, `createbigcannons:`, `vs_clockwork:`, and `SableCompat.hasPlotGridCheck()` guards across BER culling, entity culling, chunk coalescing, and particle thinning; protected Create contraptions, airships, and named/tamed/leashed/boss entities.
  - Hardened `DenseEntityOptimizer` cell indexing with `Math.floorDiv` and per-frame cell budget cleanup.
- **Hardened `InstancedBerRenderer` & `GpuParticleRenderer`**:
  - Added `onFrameStart()` resets, Minecraft fog uniform synchronization (`uFogStart`, `uFogEnd`, `uFogColor`, `uFogShape`), zero-normal protection, `LidBlockEntity` / non-main-world BER guards, translucent particle `0.1f` alpha cutoff matching vanilla, `1.21.1` `SingleQuadParticle.FacingCameraMode.LOOKAT_XYZ` guard, full GL program/texture/cull/light-layer save/restore, and OpenGL 3.3 capability checks + handle cleanup on error.
- **Hardened `BerMeshCacheManager`, `BerCaptureSource`, `CachedBerSection`, `CaptureBufferSource` & `ShadowBerCacheBridge`**:
  - Added `defaultColor`/`unsetDefaultColor` support in `CaptureBufferSource` (`mc1192`/`mc1201`), rotating validation cursor + empty-section `destroy()` + exception isolation around `rebuildIfDirty()`, full FBO/viewport/cull restoration, and shadow-pass cleanup.
- **Hardened `WorldUpscaler`, `RenderTargetViewportMixin` & `VertexBufferUpscaleMixin`**:
  - Added `RenderSystem.disableScissor()` before clear in `beginWorldPass()`, live `GL_FRAMEBUFFER_SRGB` preservation in `endWorldPass()`, `mainTarget.bindWrite(true)` restoration on shader failure or deactivation, and strict `(x == 0 && y == 0)` viewport guards so custom sub-viewports are never overwritten.

#### UX, Benchmark, Diagnostics, Config & Packaging Polish (P2)
- **Atomic Benchmark Snapshot & Disconnect Safety (`RenderPulseBenchmark`, `RenderPulseConfigData`)**: Captured and restored every tunable field via `RenderPulseConfigData.Snapshot`, wired `RenderPulseBenchmark.onLoggingOut()` across all 7 targets, and disabled the GUI Benchmark button outside a world.
- **Reliable `/renderpulse diag` & Cache Invalidation (`RenderPulseDiagnostics`, `RenderPulseProfiler`, `RenderPulseCommands`, `RenderPulseFabricCommands`, `RenderPulseScreen`, `RenderPulseHud`)**:
  - Enabled 2-second on-demand diagnostic sampling (`triggerDiagSampling`) so `/renderpulse diag` no longer prints false-positive `<1ms` verdicts when profiler HUD is hidden.
  - Added `mc.options.hideGui` check in `RenderPulseHud`, `reconcilePresetAndMaster()` in all 5 Forge/NeoForge config bridges, full cache invalidation (`GpuHudCache`, `HiZOcclusionCuller`, `BerMeshCacheManager`) on `/renderpulse hud` / `preset` / `upscale` and `ModConfigEvent.Reloading`, and `LightColorCache` hash-collision guard.
- **Tightened Version Metadata & Complete `LICENSE` Packaging (All 7 Targets)**: Narrowed MC version ranges to exact minor series (`[1.19.2,1.19.3)`, `[1.20.1,1.20.2)`, `[1.21.1,1.21.2)`, `"1.20.1"`, `"1.21.1"`) and bundled `LICENSE` into all 7 release JARs (including `1.20.1-forge`, `1.20.1-neoforge`, and `1.21.1-neoforge`).

## [3.0.4] - 2026-12-05

### 3D FSR 1.0 + Oculus / Iris Shaders & Offscreen Sky Mod Compatibility Fix (All 7 Targets)
- **Fixed Duplicate `1/scale`-Shifted Sun & Sky Contamination (e.g., Oculus 1.6.9 + Complementary + Ars Nouveau `SkyTextureHandler`)**:
  - Added `GameRendererSkyGuardMixin` (`priority = 500`, running ahead of Oculus/Iris's `MixinGameRenderer`) paired with FBO-verified offscreen target tracking in `WorldUpscaler` & `RenderTargetViewportMixin`.
  - Prevents Oculus/Iris `isSky()` shader overrides from hijacking offscreen mod `renderSky()` calls (such as Ars Nouveau's Skyweave `skyRenderTarget` at `AFTER_SKY`), stopping `ExtendedShader` from redirecting offscreen sky/sun/cloud draws into Oculus's scaled `colortex0` with a leaked native viewport.
- **Fixed Shifted / Missing Foliage Shadows Under 3D FSR + Shaders**:
  - Fixed `RenderTargetViewportMixin` clobbering Oculus/Iris's shadow map viewport (e.g., `2048×2048`) down to the scaled world viewport whenever `IrisChunkProgramOverrides.unbindFramebuffer()` or `ExtendedShader.clear()` invoked `mainTarget.bindWrite(false)` mid-shadow-pass (which previously stretched/squashed `cutout` / `cutoutMipped` foliage, entity, and translucent shadows across the shadow map).
  - Tightened `bindWrite(false)` viewport restoration to strictly skip shadow passes (`OculusCompat.isRenderingShadows()`) and only restore when leaving an offscreen target or rescuing a leaked native-resolution viewport (never overriding custom shader sub-viewports).
- **Synchronized `ShaderInstance.SCREEN_SIZE` & Hardened Iris/Oculus State**:
  - Added `VertexBufferUpscaleMixin` across MC `1.19.2`, `1.20.1`, and `1.21.1` to keep `SCREEN_SIZE` aligned with the scaled 3D `worldTarget` during main-world draws and guard against leaked native viewports after `ShaderInstance.apply()`.
  - Hardened `WorldUpscaler` per-frame Iris depth-buffer version collision checks and added `net.coderbot.iris.rendertarget.Blaze3dRenderTargetExt` support on MC `1.20.1` / `1.21.1`.
  - Updated `ShadowBerCacheBridge.drawShadowCached` to save & restore `GL_CULL_FACE` (preserving shader packs using `shadow.culling = reversed` such as Complementary r5) and updated `HiZOcclusionCuller.onAfterBlockEntities` to save & restore `GL_ACTIVE_TEXTURE` / `GL_TEXTURE_BINDING_2D` around periodic depth probes.

### Universal BER Capture Rasterizer Shield & GeckoLib / AzureLib / CelesTech Ghost-Model Fix (All 7 Targets)
- **Fixed Distant-Sky Ghost Model Flashes on CelesTech (0.1.12+) & Direct-GL / Custom-Shader BERs**:
  - Wrapped `BerMeshCacheManager.captureBlockEntity()` across MC `1.19.2`, `1.20.1`, and `1.21.1` in an OpenGL hardware **`GL_RASTERIZER_DISCARD` capture shield** plus `GL_CURRENT_PROGRAM` / `GL_DRAW_FRAMEBUFFER_BINDING` / `GL_READ_FRAMEBUFFER_BINDING` save/restore (and `BufferUploader.reset()` when dirty).
  - Any `BlockEntityRenderer` that bypasses `MultiBufferSource` and issues direct OpenGL / Tesselator / custom-shader draws during static VBO probing now produces **zero pixels on screen** and is immediately detected (`rejectReason = "direct_gl"`) and permanently bypassed on the first probe.
- **Native GeckoLib, AzureLib & CelesTech Dynamic BER Bypass**:
  - Added `software.bernie.geckolib.`, `mod.azure.azurelib.`, and `com.rushonly.` to `ModCompatRules.DYNAMIC_RENDERER_PKG_PREFIXES` (now scanning both superclasses **and** implemented interfaces recursively, e.g., `GeoRenderer`), plus `celestech:` / `celestech_` to `DYNAMIC_ECOSYSTEM_ID_PREFIXES`.
  - Prevents skeletal-animated machines (such as CelesTech's Stellar Cannon) from ever being probed with section-local `CAPTURE_POSE` matrices or having bone world-space matrices mutated.
- **Eliminated Perpetual Empty-Probe Retries**:
  - Changed `BYPASS_EMPTY` records in `BerMeshCacheManager` to remain bypassed until the block's `BlockState` changes or a network/block update invalidates the position (instead of re-probing every 120 frames forever), and extended `ANIMATED_RETRY_INTERVAL` from `300` to `1200` frames to reduce idle probe churn by 4×.

## [3.0.3] - 2026-12-05

### Critical Oculus / Iris Shader Fixes (All 7 Targets, Especially 1.19.2 Complementary Shaders)
- **Fixed Extended VertexFormat Stride/VertexCount Corruption in BER GPU VBO Cache (Root Cause of Black Sky & Instant Crash under Shaders)**:
  - Under Oculus / Iris shader packs (such as Complementary Shaders on 1.19.2 Oculus 1.6.9 and Iris 1.20.1/1.21.1), `MixinBufferBuilder` upgrades vanilla 36-byte `NEW_ENTITY` vertices to 52-byte `IrisVertexFormats.ENTITY` extended vertices.
  - Updated `BerCaptureSource` and `CachedBerSection` across MC `1.19.2`, `1.20.1`, and `1.21.1` to read the **actual** `DrawState.format()` & `DrawState.vertexCount()`, validate exact `byteLength == vertexCount * actualStride`, and upload using the actual extended `VertexFormat` (eliminating `1.44×` inflated index-buffer out-of-bounds GPU reads).
- **Fixed 1.19.2 Oculus `ExtendedShader.lastApplied` Desync & G-Buffer FBO Hygiene**:
  - Updated `HiZOcclusionCuller` across all 3 MC versions to save and restore `GL_CURRENT_PROGRAM`, `GL_ACTIVE_TEXTURE`, `GL_TEXTURE_BINDING_2D` (unit 0), and `GL_SHADER_STORAGE_BUFFER_BINDING` (slots 0 & 1) instead of forcing `glUseProgram(0)` mid-frame, keeping Oculus/Iris `ExtendedShader.lastApplied` and shader compute SSBOs 100% intact.
  - Updated `BerMeshCacheManager.drawPass` and `ShadowBerCacheBridge.drawShadowCached` across all 3 MC versions to save & restore `GL_DRAW_FRAMEBUFFER_BINDING` via `GlStateManager` so `ExtendedShader.clear()` cannot leave `mainRenderTarget` bound in place of Oculus's G-buffer or shadow FBO.
  - Moved MC `1.19.2` translucent cached BER rendering out of `destroyProgress` (opaque phase) onto Forge's `RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS` so it runs strictly after Oculus's `beginTranslucents()`.

### Deep Sable / Create: Aeronautics & StoneBlock 4 Optimizations
- **Direct Sable SubLevel API Bridge (`SableCompat`)**: Added a zero-dependency `MethodHandle` bridge to `dev.ryanhcode.sable.Sable.HELPER` (`isInPlotGrid`, `getContainingClient(BlockEntity)`, `getContainingClient(Entity)`).
  - Keeps **full overworld Chunk Hi-Z occlusion (30–60% FPS gain)** active even when Create: Aeronautics + Sable is installed, while precisely bypassing Sable's Plot Grid airship chunks (supporting both default `20.48M` plots and custom plot origins).
  - Protects airship entities and their shadows in `EntityRenderDispatcherMixin`.
- **Decompiled 1.21.1 Package & Mod Coverage**: Updated `ModCompatRules` with verified packages (`dev.eriksonn.aeronautics.`, `dev.simulated_team.simulated.`, `dev.ryanhcode.offroad.`, `dev.ryanhcode.sable.`, `net.createmod.catnip.`), added `sable:` / `aeronautics_bundled:` / `createenchantablemachinery:`, and added long spanned Create pulleys/conveyors (`rope_pulley`, `hose_pulley`, `elevator_pulley`, `gantry_carriage`, `chain_conveyor`) to built-in `NEVER_CULL` protection.

## [3.0.2] - 2026-12-05

### Create, Aeronautics & Physics Subworld Compatibility (All 7 Targets)
- **Fixed Create Mechanical Belt Items Disappearing (`create:belt`)**:
  - Excluded Create, Create addons (automatic `SafeBlockEntityRenderer` / `SmartBlockEntityRenderer` class-hierarchy detection), Create: Aeronautics (`aeronautics` / `simulated`), and Valkyrien Skies 2 (`valkyrienskies` / `clockwork` / `eureka`) dynamic BlockEntityRenderers from static 2-frame GPU VBO caching in `BerMeshCacheManager`, preventing idle/empty belts and dynamic machines from freezing stale geometry.
  - Added built-in `NEVER_CULL` protection for `create:belt`, `create:contraption`, and physics-vehicle namespaces in `BerCullingHelper` (overriding legacy 3.0.0/3.0.1 `detailBerPrefixes` configs too) so 20-block belts are never culled by controller distance or single-point Hi-Z occlusion.
- **Fixed Create: Aeronautics / VS2 / Contraption Subworld Rendering Corruption (e.g. Docking Connector Glitches)**:
  - Added fast main-world & Shipyard guards (`blockEntity.getLevel() != mc.level`, `|x/z| >= 10_000_000`, and live world-entity verification before VBO capture) at the top of `BlockEntityRenderDispatcherMixin`, `BerCullingHelper`, and `BerMeshCacheManager` so airships, physics subworlds, Create contraptions, and Ponder scenes bypass main-world culling and static VBO baking completely.
  - Guarded `HiZOcclusionCuller` against Shipyard/out-of-range chunk coordinates (`|chunkX/Z| >= 600_000` or Chebyshev distance `> 64`) and automatically yielded Chunk Hi-Z when local-origin physics subworld mods (`aeronautics` / `create_aeronautics` / `simulated`) are present.

### Performance & UX Polish
- **Create Factory Particle & Shader Shadow Refinement**: Added a generous near-field burst cap (`4m .. fullDist`, default 16 particles/tick per `2×2×2` cell) in `ParticleEngineMixin` to curb 1% Low spikes near dense single-chunk Create boilers/blaze burners without touching close-up `<4m` effects, plus a dedicated 16m shader shadow-pass detail cap for Create internal BERs (keeping main pass 100% intact).
- **GGTU Auto-Yield**: Automatically detects **GGTU** (`ggtu`) and yields RenderPulse's 3D FSR 1.0 upscaler to avoid dual-upscaler FBO/temporal-jitter conflicts.
- **`F6` Vanilla Compare (`OFF`) GUI Clarity**: Greys out and disables optimization sub-toggles, 3D FSR button, and tuning sliders when Preset = `OFF` (while preserving saved states, keeping `F8` Profiler HUD active, and preserving hover tooltips on disabled controls).

## [3.0.1] - 2026-12-05

### Bug Fixes & Compatibility
- **Fixed Forge 1.19.2 Startup Crash (`InvalidInjectionException`)**: Removed incorrect `remap = false` from `GlStateManagerBlendMixin` on MC 1.19.2 so `_blendFunc` (`m_84328_`) and `_blendFuncSeparate` (`m_84335_`) remap properly in SRG production environments (fixes GitHub Issues #1 and #2 on CTI & Enigmatica 9 Expert).
- **Fixed Full-UI Flicker with Gnetum / Exordium (All 7 Targets)**: Added dual Mixin-plugin + runtime auto-yield in `RenderPulseMixinPlugin`, `RenderPulsePlatform`, and `GpuHudCache` so RenderPulse automatically yields its offscreen GPU HUD Cache whenever **Gnetum** (`gnetum`) or **Exordium** (`exordium`) is installed, keeping all 3D world GPU optimizations active without HUD FBO contention.
- **Hardened MC 1.19.2 GL Shader & YSM Live Overlay State**: Cleared active `ShaderInstance` before custom GLSL passes in `GpuHudCache` and `WorldUpscaler` to prevent `ShaderInstance.lastProgramId` desync, and reinforced the 1.19.2 YSM extra-player live passthrough hook (`EventPriority.HIGHEST`, `GuiOverlayManager` fallback lookup, explicit 2D ortho/modelview matrix save/restore, and `endBatch()`).

## [3.0.0] - 2026-12-03

### Highlights
- Unified multi-loader monorepo (`shared/common`, `shared/mc1192`, `shared/mc1201`, `shared/mc1211`, `targets/*`) supporting **7 targets**:
  - **Forge**: `1.19.2`, `1.20.1`, `1.21.1`
  - **NeoForge**: `1.20.1` (Forge-compatible bridge), `1.21.1`
  - **Fabric**: `1.20.1`, `1.21.1`
- **Zero-Distance Section-Merged BER GPU VBO Cache**: Compiles static `BlockEntityRenderer` geometry into per-`SectionPos` static VBOs batched by `RenderType`, with 2-frame change detection and instant packet/block/light invalidation.
- **Oculus / Iris Shadow Pass VBO Reuse**: Reuses main-pass cached static BER VBOs in shader shadow passes.
- **Hi-Z 2.0 Compute Occlusion (`512×512`) + Terrain Chunk Section Culling**: Full-depth compute pyramid occluding machines, entities, and `16×16×16` Embeddium/Sodium terrain sections with fast-turn anti-flicker guards.
- **GPU Offscreen HUD Cache (`FBO`) + 6 Community UI Fixes**: Fixed HUD flicker, premultiplied alpha overexposure, `GL_FRAMEBUFFER_SRGB` washed-out menus, YSM paperdoll stall, Xaero in-world waypoint lag, and single-frame passthrough overhead.
- **Dense Drop/Mob Cell Deduplication**: Same-cell duplicate thinning without hiding visible sparse items/entities by distance or pixel size.
- **3D-Only Offscreen AMD FSR 1.0 (`EASU + RCAS`) Upscaler**: Default `OFF`; keeps `Window` dimensions and all 2D UI/HUD/fonts at 100% native resolution, compatible with Oculus/Iris depth buffer versioning (`WorldUpscaler`).
- **In-Game `F6` Config UI & Instant Hover Tooltips**: Bilingual (`zh_cn` / `en_us`) explanations, plus `/renderpulse diag` and `/renderpulse bench`.

### Verified Live Benchmarks
- **ATM9 (`1.20.1 Forge`, Shaders + FSR1 85%)**: Avg `41.9 → 72.1 FPS` (`+72%`), `1% Low 12.0 → 29.0 FPS` (`2.42×`), `P99 59.7 → 24.3 ms`.
- **ATM10 (`1.21.1 NeoForge`, 400+ mods, Iris Shaders ON, Native Res)**: Avg `61.6 → 81.6 FPS` (`+32.4%`), `1% Low 25.7 → 41.2 FPS` (`+60.0%`), `P99 29.1 → 20.1 ms`.
