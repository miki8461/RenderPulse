# RenderPulse v3.1.5

100% client-side visual rendering performance optimizer for late-game Minecraft tech & shader modpacks (**ATM9 / ATM10 / CTI / Create / Mekanism / AE2**).  
**Zero server TPS, MSPT, machine tick speed, pipe transfer rate, or item pickup side effects** *(and safe if accidentally placed in a dedicated server `mods/` folder)*.

100% 纯客户端渲染管线性能优化模组，专为后期科技/光影重型整合包设计，**绝不修改服务端 TPS、MSPT、机器产能、管道流速或物品拾取逻辑**（误放入独立服务端 `mods/` 亦可安全跳过不崩溃）。

---

## Supported Targets / 支持版本矩阵（8 端全覆盖）

| MC Version | Loader | Artifact | Verification Status |
| :--- | :--- | :--- | :--- |
| `1.19.2` | Forge | `renderpulse-forge-1.19.2-3.1.5.jar` | Live-tested lineage in CTI (Oculus 1.6.9 + Embeddium + Create) + `v3.1.5` bytecode/server-safety & CI verified |
| `1.20.1` | Forge | `renderpulse-forge-1.20.1-3.1.5.jar` | Live-verified lineage in ATM9 (`bench_20261204_172525`) + `v3.1.5` bytecode/server-safety & CI verified |
| `1.20.1` | NeoForge | `renderpulse-neoforge-1.20.1-3.1.5.jar` | Compile, bytecode/refmap, server-safety & CI verified (1.20.1 Forge-compatible bridge) |
| `1.20.1` | Fabric | `renderpulse-fabric-1.20.1-3.1.5.jar` | Compile, Intermediary refmap & CI verified (Fabric API) |
| `1.21.1` | NeoForge | `renderpulse-neoforge-1.21.1-3.1.5.jar` | Live-verified lineage in ATM10 (`bench_20261203_220256`) + `v3.1.5` Flerovium/RuOK/Sodium 0.6 & 0.8 & BER hot-path verified |
| `1.21.1` | Fabric | `renderpulse-fabric-1.21.1-3.1.5.jar` | Compile, Intermediary refmap & CI verified (Fabric API) |
| `1.21.1` | Forge | `renderpulse-forge-1.21.1-3.1.5.jar` | Compile, bytecode, server-safety & CI verified |
| `1.21.11` | Fabric | `renderpulse-fabric-1.21.11-3.1.5.jar` | Live-verified on MC 1.21.11 + Fabric API 0.141.7 + Sodium 0.8.14 (Hi-Z 2.0 ARB 512×512, 3D FSR 1.0, GPU Instanced Particles, Dense Entity Dedup) |

### Release Bundles / 按加载器分包下载
- [`RenderPulse-v3.1.5-Forge.zip`](https://github.com/miki8461/RenderPulse/releases/download/v3.1.5/RenderPulse-v3.1.5-Forge.zip) — `1.19.2` + `1.20.1` + `1.21.1`
- [`RenderPulse-v3.1.5-NeoForge.zip`](https://github.com/miki8461/RenderPulse/releases/download/v3.1.5/RenderPulse-v3.1.5-NeoForge.zip) — `1.20.1` + `1.21.1`
- [`RenderPulse-v3.1.5-Fabric.zip`](https://github.com/miki8461/RenderPulse/releases/download/v3.1.5/RenderPulse-v3.1.5-Fabric.zip) — `1.20.1` + `1.21.1` + `1.21.11`
- [`SHA256SUMS.txt`](https://github.com/miki8461/RenderPulse/releases/download/v3.1.5/SHA256SUMS.txt) — SHA-256 checksums for all 8 compiled JARs (see [GitHub Releases `v3.1.5`](https://github.com/miki8461/RenderPulse/releases/tag/v3.1.5))

---

## Core Pipelines / 核心优化管线

> Detailed technical implementation & GL/Mixin internals: **[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)** (技术实现与架构文档).

1. **Zero-Distance Section-Merged BER GPU VBO Cache**：将静态/低频 `BlockEntityRenderer` 按 `16×16×16` 区块段合并为静态 GPU VBO，自动探测并绕过动态动画与特殊通道方块实体。
2. **Iris / Oculus Shadow Pass BER VBO Reuse**：在开启光影的阴影渲染通道中直接复用主通道静态 BER VBO，显著压低 Shadow Pass 耗时。
3. **Hi-Z 2.0 Compute Occlusion (`512×512`) + Terrain Chunk Section Culling**：基于 OpenGL Compute Shader 的全深度 `512×512` 层次深度金字塔，覆盖机器、实体与 Embeddium/Sodium `16×16×16` 地形区块段（含防闪烁保护）。
4. **GPU Offscreen HUD Cache (`FBO` Compositor)**：对 2D HUD 进行帧率感知离屏缓存与增量刷新，同时以原生帧率实时透传 Xaero 小地图世界路径点与 YSM 纸娃娃，不泛白、不发灰。
5. **Dense Drop / Mob Cell Deduplication**：仅对同一单元格内超密堆积的同类掉落物、经验球和普通生物做**仅视觉**同屏去重，不按距离盲目隐藏视野内稀疏实体。
6. **Chunk Rebuild Coalescing & Byte-Budget Pacing**：防抖合并高频方块状态触发的区块网格重建，并以双层字节预算流式平滑上传 GPU。
7. **GPU Instanced Particles (`glDrawArraysInstanced`) + Spatial Thinning**：纯 GPU 展开公告板粒子并通过空间格限流过密装饰粒子。
8. **3D-Only Offscreen AMD FSR 1.0 (`EASU + RCAS`) Upscaler** *(默认 `OFF`)*：严格只缩放 3D 世界缓冲，**绝不修改 `Window` 分辨率**，菜单/字体/小地图保持 100% 原生清晰度，兼容 Vanilla 与 Iris/Oculus 光影。

---

## Verified In-Game Benchmarks / 实机跑分实录

All benchmarks below were recorded with RenderPulse's stationary A/B runner (`/renderpulse bench`) inside live modpacks already running **Embeddium / Sodium**:

- **ATM9 (`Forge 1.20.1`, Shaders ON + 3D FSR1 `75%`, `649` BERs, [`bench_20261204_172525`])**: Avg `33.6 → 77.6 FPS` (**+131.0%**), `1% Low 21.6 → 42.7 FPS` (**1.98×**), `P99 39.6 → 19.7 ms` (**-50.2%**), `HUD Skip 90%`.
- **ATM9 (`Forge 1.20.1`, Shaders ON + 3D FSR1 `75%`, Hi-Z Wall Base)**: Avg `41.9 → 72.0 FPS` (**+72.0%**), `1% Low 12.0 → 29.0 FPS` (**2.42×**), `P99 59.7 → 24.3 ms`, Chunk Hi-Z culled `519/925 (56.1%)`, Shadow Pass `7.19 → 1.63 ms`.
- **ATM10 (`NeoForge 1.21.1`, 400+ mods, No Shaders + 3D `QUALITY_85`, `983` BERs)**: Avg `117.6 → 236.2 FPS` (**+100.9%**), `1% Low 60.2 → 100.2 FPS` (**+66.3%**), BER Java time `2.20 → 0.16 ms` (**-92.7%**), `HUD Skip 91%`.
- **ATM10 (`NeoForge 1.21.1`, 400+ mods, Iris Shaders ON + 3D `QUALITY_85`, `781` BERs)**: Avg `59.8 → 96.4 FPS` (**+61.2%**), `1% Low 10.1 → 45.5 FPS` (`BALANCED`), BER Java time `3.45 → 0.15 ms` (**-95.7%**).

---

## Controls & Commands / 快捷键与指令

- **`F6`** (configurable): Open RenderPulse interactive settings GUI (with instant hover tooltips).
- **`F8`** (configurable): Toggle live Profiler Telemetry HUD.
- `/renderpulse` | `/renderpulse gui` — Open configuration GUI.
- `/renderpulse preset <balanced|ultra|off>` — Switch presets (`OFF` = vanilla A/B baseline).
- `/renderpulse upscale <off|85|75|67>` — Toggle 3D-only FSR 1.0 upscaler (`OFF` by default).
- `/renderpulse bench [seconds]` — Run automated stationary A/B benchmark (`OFF → BALANCED → ULTRA`) and save JSON report to `renderpulse-benchmarks/`.
- `/renderpulse diag` — Run full pipeline diagnostic & bottleneck verdict and save JSON report.
- `/renderpulse cache clear` — Invalidate all BER GPU VBO caches for immediate rebuild.
- `/renderpulse hud` | `/renderpulse status` — Toggle HUD or print single-line live stats.

---

## When RenderPulse Helps Most & Compatibility Matrix / 适用场景与兼容矩阵

### 1. CPU vs GPU Bottleneck / 为什么科技包涨帧明显、纯光追冒险包可能变化不大？
- **Best fit (CPU render-thread bottlenecks / 最显著收益场景)**: Late-game tech bases (ATM9/10, CTI, Mekanism, AE2, Create, storage rooms, mob farms, dense particles/HUDs) where Java single-thread BER traversal, shadow-pass re-submission, and unoccluded underground chunks saturate the CPU.
- **GPU-bound adventure packs with heavy Path-Tracing / Parallax shaders (纯显卡瓶颈场景)**: When a lightweight scene runs ultra-heavy shaders (e.g., **IterationRP / ITRP, Sundial, SEUS PTGI, Eclipse** with parallax) and GPU utilization is pinned at 99%, CPU-side optimizations alone cannot dramatically raise FPS — use `/renderpulse diag` to inspect your actual bottleneck, or try `F6 → 3D FSR 1.0 (85% / 75%)` to relieve GPU fillrate.

### 2. Optimization Mods & Shaders Compatibility / 常见优化模组与光影兼容说明

| Mod / Shader | Behavior in RenderPulse `v3.0.7+` | Recommendation / Note |
| :--- | :--- | :--- |
| **Sodium / Embeddium / Iris (1.7 & 1.8) / Oculus (1.6 & 1.7)** | Native complementary integration | Recommended core pair; BER shadow VBO reuse & Hi-Z hook directly into them across 1.19.2–1.21.1. |
| **Gnetum / Exordium** | **Auto-yields** RenderPulse HUD Cache (Mixin + runtime) | Keep both safely. *Note:* Gnetum 2.1.x on Forge 1.19.2 fails to match mod IDs for JARs with non-ASCII prefixes (e.g., `[Xaero的小地图]`), which can cause Xaero waypoint ghosting or YSM HUD flicker even with RenderPulse `OFF` — remove Chinese filename prefixes on those JARs or disable Gnetum if affected. |
| **GGTU / ResolutionControl(+)** | **Auto-yields** RenderPulse 3D FSR 1.0 | Avoids dual-upscaler FBO/temporal-jitter conflicts automatically. |
| **Flerovium** | **Auto-yields** RenderPulse GPU Particle batcher | Keeps BER VBO Cache, Shadow Reuse, Hi-Z, Entity Dedup, and 3D FSR active without particle Mixin clashes. |
| **VulkanMod / Vivecraft / Immersive Portals** | **Auto-bypassed** (VulkanMod disables GL pipelines; Vivecraft yields FSR/Hi-Z; Immersive Portals bypasses nested portal views) | Safe coexistence without crashes or broken reflections/portals. |
| **ModernUI / ImmediatelyFast / TACZ / SlashBlade / CarryOn** | Native GL33 Sampler + Stencil isolation, `hud_batching` flush alignment, live TACZ gun HUD bypass, `noCulling` & non-main-world BER shields | Coexists cleanly out of the box; all sub-modules remain individually toggleable in `F6`. |
| **Path-Tracing / Voxel-GI Shaders** (`IterationRP / ITRP`, `Eclipse`, `Sundial`, `Rethinking Voxels`, `SEUS PTGI`, `Continuum RT`, `NostalgiaVX`) | **Auto-hardened** (validated Image Unit 0/1 & depth-stencil mode restore + strict camera-rotation Chunk Hi-Z guard) | Eliminates compute image clobbering and dark-room edge sky-leak flashes on camera turns. If any edge flash persists under an experimental pack, disable `enableChunkHiZOcclusion` in config or toggle `GPU Hi-Z` in `F6`. |
| **Create / Create: Aeronautics / Sable / VS2 / GeckoLib 3 & 4** | Native dynamic bypass + `SableCompat` SubLevel bridge + `GL_RASTERIZER_DISCARD` capture shield + instant `blockChanged` refresh | Belts, contraptions, airships, drawers, and skeletal machines update cleanly while overworld Chunk Hi-Z stays active. |

---

## Repository Layout & Building / 仓库结构与构建

```text
renderpulse-v3/
├── .github/                  # GitHub Actions CI + Release automation & Issue templates
├── docs/
│   └── ARCHITECTURE.md       # Technical implementation & OpenGL/Mixin architecture guide
├── releases/
│   └── v3.1.0/               # Per-loader prebuilt ZIP bundles (Forge / NeoForge / Fabric) + SHA256SUMS.txt
├── shared/
│   ├── common/               # Loader-agnostic config store, JSON persistence, shaders, profiler, budget tracker
│   ├── mc1192/               # MC 1.19.2 shared client pipelines & mixins
│   ├── mc1201/               # MC 1.20.1 shared client pipelines & mixins
│   ├── mc1211/               # MC 1.21.1 shared client pipelines & mixins
│   └── mc12111/              # MC 1.21.11 shared client pipelines & mixins (GL 3.3 Core + ARB, Extract/Draw)
├── targets/
│   ├── 1.19.2-forge/
│   ├── 1.20.1-forge/
│   ├── 1.20.1-neoforge/
│   ├── 1.20.1-fabric/
│   ├── 1.21.1-neoforge/
│   ├── 1.21.1-fabric/
│   └── 1.21.1-forge/
├── scripts/build-all.ps1
├── CHANGELOG.md
├── CONTRIBUTING.md
├── THIRD_PARTY_NOTICES.md
└── LICENSE (MIT)
```

Each target builds standalone with Gradle 8.13 (or automatically in GitHub Actions via `.github/workflows/build.yml`):
- `1.19.2-forge`, `1.20.1-forge`, `1.20.1-neoforge`, `1.20.1-fabric` require **JDK 17**.
- `1.21.1-neoforge`, `1.21.1-fabric`, `1.21.1-forge` require **JDK 21**.
- Or run `.\scripts\build-all.ps1` on Windows (`JAVA_HOME_17`, `JAVA_HOME_21`, `GRADLE_EXE` / `PATH`).

License: [MIT](LICENSE) © 2026 JGX — Third-party attributions in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
