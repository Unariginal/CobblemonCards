package com.howlite.cobblemoncards.mixin;

import com.howlite.cobblemoncards.render.PokemonPortraitCache;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Renders queued card portraits at the start of each frame, before the world and GUI are drawn,
 * while Minecraft's shared buffer source is still empty. Works the same on Fabric and NeoForge.
 */
@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {

    @Inject(method = "render(Lnet/minecraft/client/DeltaTracker;Z)V", at = @At("HEAD"))
    private void cobblemoncards$renderQueuedPortraits(DeltaTracker deltaTracker, boolean renderLevel, CallbackInfo ci) {
        PokemonPortraitCache.processQueue();
    }
}
