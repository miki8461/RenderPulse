package com.renderpulse.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Matrix3f;
import com.mojang.math.Matrix4f;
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

/**
 * Renders a lightweight 6-face proxy cube (24 vertices) for culled no-static-model BERs.
 * Supports TEXTURED (soft-sampled block atlas sprite) and FLAT (solid color) modes.
 */
public final class ProxyCubeRenderer {

    private static final ResourceLocation WHITE_TEX =
            new ResourceLocation("minecraft", "textures/block/white_concrete.png");

    private static final ResourceLocation SPR_OAK_PLANKS = new ResourceLocation("minecraft", "block/oak_planks");
    private static final ResourceLocation SPR_BARREL = new ResourceLocation("minecraft", "block/barrel_side");
    private static final ResourceLocation SPR_OBSIDIAN = new ResourceLocation("minecraft", "block/obsidian");
    private static final ResourceLocation SPR_SPAWNER = new ResourceLocation("minecraft", "block/spawner");
    private static final ResourceLocation SPR_IRON = new ResourceLocation("minecraft", "block/iron_block");
    private static final ResourceLocation SPR_CRYSTAL = new ResourceLocation("minecraft", "block/light_blue_stained_glass");
    private static final RenderType BLOCK_ATLAS_RENDER_TYPE = RenderType.entityCutoutNoCull(InventoryMenu.BLOCK_ATLAS);
    private static final RenderType WHITE_RENDER_TYPE = RenderType.entityCutoutNoCull(WHITE_TEX);

    private ProxyCubeRenderer() {}

    public static void renderProxy(BlockEntity be, PoseStack poseStack, MultiBufferSource bufferSource, String typeId) {
        RenderPulseConfigData.ProxyLodMode mode = RenderPulseConfigData.proxyLodMode;
        if (mode == RenderPulseConfigData.ProxyLodMode.OFF) return;
        typeId = typeId == null ? "" : typeId;

        int packedLight = 0x00F000F0;
        if (be.getLevel() != null) {
            packedLight = LevelRenderer.getLightColor(be.getLevel(), be.getBlockPos());
        }

        float minX = 0.0625f;
        float maxX = 0.9375f;
        float minY = 0.0f;
        float maxY = 0.875f;
        float minZ = 0.0625f;
        float maxZ = 0.9375f;

        if (typeId.contains("io_crystal")) {
            minX = 0.30f; maxX = 0.70f;
            minY = 0.25f; maxY = 0.75f;
            minZ = 0.30f; maxZ = 0.70f;
        } else if (typeId.contains("barrel") || typeId.contains("spawner")) {
            minX = 0.02f; maxX = 0.98f;
            minY = 0.02f; maxY = 0.98f;
            minZ = 0.02f; maxZ = 0.98f;
        }

        PoseStack.Pose pose = poseStack.last();
        Matrix4f m = pose.pose();
        Matrix3f n = pose.normal();

        if (mode == RenderPulseConfigData.ProxyLodMode.TEXTURED) {
            TextureAtlasSprite sprite = Minecraft.getInstance()
                    .getTextureAtlas(InventoryMenu.BLOCK_ATLAS)
                    .apply(pickSpriteId(typeId));
            float u0 = sprite.getU0();
            float u1 = sprite.getU1();
            float v0 = sprite.getV0();
            float v1 = sprite.getV1();
            VertexConsumer vc = bufferSource.getBuffer(BLOCK_ATLAS_RENDER_TYPE);
            drawBox(vc, m, n, minX, minY, minZ, maxX, maxY, maxZ, u0, v0, u1, v1, 1.0f, 1.0f, 1.0f, packedLight);
        } else {
            int rgb = pickFlatColor(typeId);
            float r = ((rgb >> 16) & 0xFF) / 255.0f;
            float g = ((rgb >> 8) & 0xFF) / 255.0f;
            float b = (rgb & 0xFF) / 255.0f;
            VertexConsumer vc = bufferSource.getBuffer(WHITE_RENDER_TYPE);
            drawBox(vc, m, n, minX, minY, minZ, maxX, maxY, maxZ, 0f, 0f, 1f, 1f, r, g, b, packedLight);
        }
    }

    private static void drawBox(
            VertexConsumer vc, Matrix4f m, Matrix3f n,
            float x0, float y0, float z0, float x1, float y1, float z1,
            float u0, float v0, float u1, float v1,
            float r, float g, float b, int light
    ) {
        // Top (+Y)
        quad(vc, m, n, x0, y1, z0, x0, y1, z1, x1, y1, z1, x1, y1, z0, u0, v0, u1, v1, r, g, b, light, 0, 1, 0);
        // Bottom (-Y)
        quad(vc, m, n, x0, y0, z1, x0, y0, z0, x1, y0, z0, x1, y0, z1, u0, v0, u1, v1, r * 0.7f, g * 0.7f, b * 0.7f, light, 0, -1, 0);
        // North (-Z)
        quad(vc, m, n, x1, y1, z0, x1, y0, z0, x0, y0, z0, x0, y1, z0, u0, v0, u1, v1, r * 0.86f, g * 0.86f, b * 0.86f, light, 0, 0, -1);
        // South (+Z)
        quad(vc, m, n, x0, y1, z1, x0, y0, z1, x1, y0, z1, x1, y1, z1, u0, v0, u1, v1, r * 0.86f, g * 0.86f, b * 0.86f, light, 0, 0, 1);
        // West (-X)
        quad(vc, m, n, x0, y1, z0, x0, y0, z0, x0, y0, z1, x0, y1, z1, u0, v0, u1, v1, r * 0.78f, g * 0.78f, b * 0.78f, light, -1, 0, 0);
        // East (+X)
        quad(vc, m, n, x1, y1, z1, x1, y0, z1, x1, y0, z0, x1, y1, z0, u0, v0, u1, v1, r * 0.78f, g * 0.78f, b * 0.78f, light, 1, 0, 0);
    }

    private static void quad(
            VertexConsumer vc, Matrix4f m, Matrix3f n,
            float x0, float y0, float z0,
            float x1, float y1, float z1,
            float x2, float y2, float z2,
            float x3, float y3, float z3,
            float u0, float v0, float u1, float v1,
            float r, float g, float b, int light,
            float nx, float ny, float nz
    ) {
        vc.vertex(m, x0, y0, z0).color(r, g, b, 1.0f).uv(u0, v0).overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(n, nx, ny, nz).endVertex();
        vc.vertex(m, x1, y1, z1).color(r, g, b, 1.0f).uv(u0, v1).overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(n, nx, ny, nz).endVertex();
        vc.vertex(m, x2, y2, z2).color(r, g, b, 1.0f).uv(u1, v1).overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(n, nx, ny, nz).endVertex();
        vc.vertex(m, x3, y3, z3).color(r, g, b, 1.0f).uv(u1, v0).overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(n, nx, ny, nz).endVertex();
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
