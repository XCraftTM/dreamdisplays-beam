package dev.xcrafttm.ddbeam.client.mixin;

import com.dreamdisplays.platform.client.display.screen.DisplayScreen;
import com.dreamdisplays.platform.client.render.screen.layer.LayerCanvas;
import com.dreamdisplays.platform.client.render.screen.layer.PictureLayer;
import com.dreamdisplays.platform.client.render.screen.layer.ScreenLayerKt;
import dev.xcrafttm.ddbeam.client.cast.Casts;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Draws a cast on its display instead of the display's own picture, through Dream Displays' picture layer: same
 * surface geometry (including rotation and conforming surfaces), unlit pipeline and shader pack handling as its videos.
 */
@Mixin(value = PictureLayer.class, remap = false)
public abstract class PictureLayerMixin {
    @Inject(method = "draw", at = @At("HEAD"), cancellable = true, require = 0)
    private void ddbeam$drawCast(DisplayScreen screen, LayerCanvas canvas, CallbackInfo ci) {
        var type = Casts.renderTypeFor(screen.getUuid());
        if (type == null) return;
        int c = (int) (Math.max(0f, Math.min(1f, screen.getBrightness())) * 255f);
        canvas.emit(type, canvas.getSurface().getQuads(), 0f, ScreenLayerKt.gray(c), false, 0f, 0f, 0f, 0f);
        ci.cancel();
    }
}
