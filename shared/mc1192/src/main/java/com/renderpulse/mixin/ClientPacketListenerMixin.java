package com.renderpulse.mixin;

import com.renderpulse.client.bercache.BerMeshCacheManager;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundBlockEventPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Invalidates cached BlockEntity meshes immediately when the server updates block states,
 * block entity NBT data (drawer counts, fluid levels, machine states), block events, or unloads chunks.
 */
@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerMixin {

    @Inject(method = "handleBlockEntityData", at = @At("TAIL"))
    private void renderpulse$onBlockEntityData(ClientboundBlockEntityDataPacket packet, CallbackInfo ci) {
        if (packet != null) {
            BerMeshCacheManager.invalidatePosAndNeighbors(packet.getPos());
        }
    }

    @Inject(method = "handleBlockUpdate", at = @At("TAIL"))
    private void renderpulse$onBlockUpdate(ClientboundBlockUpdatePacket packet, CallbackInfo ci) {
        if (packet != null) {
            BerMeshCacheManager.invalidatePosAndNeighbors(packet.getPos());
        }
    }

    @Inject(method = "handleBlockEvent", at = @At("TAIL"))
    private void renderpulse$onBlockEvent(ClientboundBlockEventPacket packet, CallbackInfo ci) {
        if (packet != null) {
            BerMeshCacheManager.invalidatePosAndNeighbors(packet.getPos());
        }
    }

    @Inject(method = "handleChunkBlocksUpdate", at = @At("TAIL"))
    private void renderpulse$onSectionBlocksUpdate(ClientboundSectionBlocksUpdatePacket packet, CallbackInfo ci) {
        if (packet != null) {
            packet.runUpdates((pos, state) -> BerMeshCacheManager.invalidatePosAndNeighbors(pos));
        }
    }

    @Inject(method = "handleForgetLevelChunk", at = @At("TAIL"))
    private void renderpulse$onForgetChunk(ClientboundForgetLevelChunkPacket packet, CallbackInfo ci) {
        if (packet != null) {
            BerMeshCacheManager.invalidateChunk(packet.getX(), packet.getZ());
        }
    }
}
