package dev.xcrafttm.ddbeam.client.mixin;

import com.dreamdisplays.platform.client.display.screen.DisplayScreen;
import com.dreamdisplays.platform.client.render.screen.layer.LayerCanvas;
import com.dreamdisplays.platform.client.render.screen.layer.PlaceholderLayer;
import dev.xcrafttm.ddbeam.client.cast.Casts;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Keeps Dream Displays' loading placeholder from covering an active cast on a display without a video. */
@Mixin(value = PlaceholderLayer.class, remap = false)
public abstract class PlaceholderLayerMixin {
    @Inject(method = "draw", at = @At("HEAD"), cancellable = true, require = 0)
    private void ddbeam$hidePlaceholderWhileCasting(DisplayScreen screen, LayerCanvas canvas, CallbackInfo ci) {
        if (Casts.renderTypeFor(screen.getUuid()) != null) {
            ci.cancel();
        }
    }
}
