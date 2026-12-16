package dev.xcrafttm.ddbeam.client.mixin;

import com.dreamdisplays.platform.client.display.screen.DisplayScreen;
import com.dreamdisplays.platform.client.render.screen.ScreenRenderer;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.xcrafttm.ddbeam.client.cast.Casts;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Lets Dream Displays' renderer visit displays that have no video of their own while a cast is active on them.
 * The cast picture itself is emitted in {@link PictureLayerMixin}.
 */
@Mixin(value = ScreenRenderer.class, remap = false)
public abstract class ScreenRendererMixin {
    @WrapOperation(
            method = "collect",
            at = @At(value = "INVOKE", target = "Lcom/dreamdisplays/platform/client/display/screen/DisplayScreen;getHasTexture()Z"),
            require = 0)
    private boolean ddbeam$drawWithCast(DisplayScreen screen, Operation<Boolean> original) {
        return original.call(screen) || Casts.covers(screen.getUuid());
    }
}
