package com.renderpulse.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.renderpulse.config.RenderPulseConfigData;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.joml.Matrix4f;

public final class ProxyCubeRenderer {

    private static final ResourceLocation WHITE_TEX = ResourceLocation.withDefaultNamespace("textures/block/white_concrete.png");
    private static final ResourceLocation SPR_OAK_PLANKS = ResourceLocation.withDefaultNamespace("block/oak_planks");
    private static final ResourceLocation SPR_BARREL = ResourceLocation.withDefaultNamespace("block/barrel_side");
    private static final ResourceLocation SPR_OBSIDIAN = ResourceLocation.withDefaultNamespace("block/obsidian");
    private static final ResourceLocation SPR_SPAWNER = ResourceLocation.withDefaultNamespace("block/spawner");
    private static final ResourceLocation SPR_IRON = ResourceLocation.withDefaultNamespace("block/iron_block");
    private static final ResourceLocation SPR_CRYSTAL = ResourceLocation.withDefaultNamespace("block/light_blue_stained_glass");
    private static final RenderType BLOCK_ATLAS_RENDER_TYPE = RenderType.entityCutoutNoCull(InventoryMenu.BLOCK_ATLAS);
    private static final RenderType WHITE_RENDER_TYPE = RenderType.entityCutoutNoCull(WHITE_TEX);

    private ProxyCubeRenderer() {}

    public static void renderProxy(BlockEntity be, PoseStack poseStack, MultiBufferSource bufferSource, String typeId) {
        RenderPulseConfigData.ProxyLodMode mode = RenderPulseConfigData.proxyLodMode;
        if (mode == RenderPulseConfigData.ProxyLodMode.OFF) return;
        typeId = typeId == null ? "" : typeId;

        int packedLight = be.getLevel() != null
                ? LevelRenderer.getLightColor(be.getLevel(), be.getBlockPos())
                : 0x00F000F0;

        float minX = 0.0625f, maxX = 0.9375f, minY = 0.0f, maxY = 0.875f, minZ = 0.0625f, maxZ = 0.9375f;
        if (typeId.contains("io_crystal")) {
            minX = 0.30f; maxX = 0.70f; minY = 0.25f; maxY = 0.75f; minZ = 0.30f; maxZ = 0.70f;
        } else if (typeId.contains("barrel") || typeId.contains("spawner")) {
            minX = 0.02f; maxX = 0.98f; minY = 0.02f; maxY = 0.98f; minZ = 0.02f; maxZ = 0.98f;
        }

        PoseStack.Pose pose = poseStack.last();
        Matrix4f m = pose.pose();

        if (mode == RenderPulseConfigData.ProxyLodMode.TEXTURED) {
            TextureAtlasSprite sprite = Minecraft.getInstance().getTextureAtlas(InventoryMenu.BLOCK_ATLAS).apply(pickSpriteId(typeId));
            VertexConsumer vc = bufferSource.getBuffer(BLOCK_ATLAS_RENDER_TYPE);
            drawBox(vc, pose, m, minX, minY, minZ, maxX, maxY, maxZ,
                    sprite.getU0(), sprite.getV0(), sprite.getU1(), sprite.getV1(), 1.0f, 1.0f, 1.0f, packedLight);
        } else {
            int rgb = pickFlatColor(typeId);
            float r = ((rgb >> 16) & 0xFF) / 255.0f;
            float g = ((rgb >> 8) & 0xFF) / 255.0f;
            float b = (rgb & 0xFF) / 255.0f;
            VertexConsumer vc = bufferSource.getBuffer(WHITE_RENDER_TYPE);
            drawBox(vc, pose, m, minX, minY, minZ, maxX, maxY, maxZ, 0f, 0f, 1f, 1f, r, g, b, packedLight);
        }
    }

    private static void drawBox(
            VertexConsumer vc, PoseStack.Pose pose, Matrix4f m,
            float x0, float y0, float z0, float x1, float y1, float z1,
            float u0, float v0, float u1, float v1,
            float r, float g, float b, int light
    ) {
        quad(vc, pose, m, x0, y1, z0, x0, y1, z1, x1, y1, z1, x1, y1, z0, u0, v0, u1, v1, r, g, b, light, 0, 1, 0);
        quad(vc, pose, m, x0, y0, z1, x0, y0, z0, x1, y0, z0, x1, y0, z1, u0, v0, u1, v1, r * 0.7f, g * 0.7f, b * 0.7f, light, 0, -1, 0);
        quad(vc, pose, m, x1, y1, z0, x1, y0, z0, x0, y0, z0, x0, y1, z0, u0, v0, u1, v1, r * 0.86f, g * 0.86f, b * 0.86f, light, 0, 0, -1);
        quad(vc, pose, m, x0, y1, z1, x0, y0, z1, x1, y0, z1, x1, y1, z1, u0, v0, u1, v1, r * 0.86f, g * 0.86f, b * 0.86f, light, 0, 0, 1);
        quad(vc, pose, m, x0, y1, z0, x0, y0, z0, x0, y0, z1, x0, y1, z1, u0, v0, u1, v1, r * 0.78f, g * 0.78f, b * 0.78f, light, -1, 0, 0);
        quad(vc, pose, m, x1, y1, z1, x1, y0, z1, x1, y0, z0, x1, y1, z0, u0, v0, u1, v1, r * 0.78f, g * 0.78f, b * 0.78f, light, 1, 0, 0);
    }

    private static void quad(
            VertexConsumer vc, PoseStack.Pose pose, Matrix4f m,
            float x0, float y0, float z0, float x1, float y1, float z1,
            float x2, float y2, float z2, float x3, float y3, float z3,
            float u0, float v0, float u1, float v1,
            float r, float g, float b, int light, float nx, float ny, float nz
    ) {
        vc.addVertex(m, x0, y0, z0).setColor(r, g, b, 1.0f).setUv(u0, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, nx, ny, nz);
        vc.addVertex(m, x1, y1, z1).setColor(r, g, b, 1.0f).setUv(u0, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, nx, ny, nz);
        vc.addVertex(m, x2, y2, z2).setColor(r, g, b, 1.0f).setUv(u1, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, nx, ny, nz);
        vc.addVertex(m, x3, y3, z3).setColor(r, g, b, 1.0f).setUv(u1, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, nx, ny, nz);
    }

    private static ResourceLocation pickSpriteId(String id) {
        if (id == null) return SPR_OAK_PLANKS;
        if (id.contains("ender_chest")) return SPR_OBSIDIAN;
        if (id.contains("barrel")) return SPR_BARREL;
        if (id.contains("spawner")) return SPR_SPAWNER;
        if (id.contains("ironchest")) return SPR_IRON;
        if (id.contains("io_crystal")) return SPR_CRYSTAL;
        else return SPR_OAK_PLANKS;
    }

    private static int pickFlatColor(String id) {
        if (id.contains("ender_chest")) return 0x2B1E3D;
        if (id.contains("chest") || id.contains("barrel")) return 0x9E7848;
        if (id.contains("io_crystal")) return 0x38D6FF;
        if (id.contains("spawner")) return 0x2F4654;
        return 0x7A828E;
    }
}
