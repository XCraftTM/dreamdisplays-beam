package dev.xcrafttm.ddbeam.client.mixin;

import com.dreamdisplays.platform.client.display.screen.DisplayScreen;
import com.dreamdisplays.platform.client.render.screen.layer.LayerCanvas;
import com.dreamdisplays.platform.client.render.screen.layer.SubtitleLayer;
import dev.xcrafttm.ddbeam.client.cast.Casts;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Keeps Dream Displays' paused video subtitles from drawing over an active cast. */
@Mixin(value = SubtitleLayer.class, remap = false)
public abstract class SubtitleLayerMixin {
    @Inject(method = "draw", at = @At("HEAD"), cancellable = true, require = 0)
    private void ddbeam$hideSubtitlesWhileCasting(DisplayScreen screen, LayerCanvas canvas, CallbackInfo ci) {
        if (Casts.covers(screen.getUuid())) {
            ci.cancel();
        }
    }
}
