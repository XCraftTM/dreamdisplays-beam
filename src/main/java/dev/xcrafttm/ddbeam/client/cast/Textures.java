package dev.xcrafttm.ddbeam.client.cast;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
//#if MC >= 26.4
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.TextureResources;
//#elif MC >= 26.3
import com.mojang.renderpearl.api.textures.FilterMode;
import net.minecraft.client.renderer.texture.DynamicTexture;
//#elif MC >= 1.21.11
import com.mojang.blaze3d.textures.FilterMode;
import net.minecraft.client.renderer.texture.DynamicTexture;
//#else
import com.mojang.blaze3d.platform.GlStateManager;
import net.minecraft.client.renderer.texture.DynamicTexture;
import org.lwjgl.opengl.GL11;
//#endif
//#if MC >= 1.21.11 && MC < 26.2
import com.mojang.blaze3d.platform.NativeImage;
//#endif

import java.nio.ByteBuffer;

/**
 * Textures that Beam fills with RGBA pixels (cast pictures, previews), on every Minecraft version: through
 * {@code TextureResources} + {@code ExternalTextureProvider} from 26.4, through {@code DynamicTexture} and the
 * GPU command encoder from 1.21.11 – 26.3, and through OpenGL before. Linearly filtered, like Dream Displays' video
 * textures.
 */
public final class Textures {
    private Textures() {
    }

    /** Version-neutral handle to one Beam GPU texture. */
    public static final class Tex implements AutoCloseable {
        private boolean closed;
        //#if MC >= 26.4
        final GpuTexture texture;
        final TextureResources resources;

        Tex(int width, int height) {
            GpuDevice device = RenderSystem.getDevice();
            GpuTexture tex = device.createTexture("ddbeam",
                    GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
                    GpuFormat.RGBA8_UNORM, width, height, 1, 1);
            GpuTextureView view = null;
            try {
                view = device.createTextureView(tex);
                GpuSampler sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
                this.texture = tex;
                this.resources = new TextureResources(tex, view, sampler);
            } catch (Throwable t) {
                if (view != null) {
                    try { view.close(); } catch (Throwable ignored) {}
                }
                try { tex.close(); } catch (Throwable ignored) {}
                throw t;
            }
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            resources.close();
        }
        //#else
        final DynamicTexture texture;

        Tex(DynamicTexture texture) {
            this.texture = texture;
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            texture.close();
        }
        //#endif
    }

    public static Tex create(int width, int height) {
        //#if MC >= 26.4
        return new Tex(width, height);
        //#elif MC >= 1.21.11
        return new Tex(new Linear(width, height));
        //#else
        DynamicTexture texture = new DynamicTexture(width, height, false);
        texture.setFilter(true, false);
        return new Tex(texture);
        //#endif
    }

    /** Render thread. */
    public static void write(Tex tex, ByteBuffer rgba, int width, int height) {
        //#if MC >= 26.4
        RenderSystem.getDevice().createCommandEncoder().writeToTexture(tex.texture, rgba, 0, 0, 0, 0, width, height);
        //#elif MC >= 26.2
        RenderSystem.getDevice().createCommandEncoder().writeToTexture(tex.texture.getTexture(), rgba, 0, 0, 0, 0, width, height);
        //#elif MC >= 1.21.11
        RenderSystem.getDevice().createCommandEncoder().writeToTexture(tex.texture.getTexture(), rgba, NativeImage.Format.RGBA, 0, 0, 0, 0, width, height);
        //#else
        GlStateManager._bindTexture(tex.texture.getId());
        GlStateManager._pixelStore(GL11.GL_UNPACK_ROW_LENGTH, 0);
        GlStateManager._pixelStore(GL11.GL_UNPACK_SKIP_PIXELS, 0);
        GlStateManager._pixelStore(GL11.GL_UNPACK_SKIP_ROWS, 0);
        GlStateManager._pixelStore(GL11.GL_UNPACK_ALIGNMENT, 4);
        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, width, height, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, rgba);
        //#endif
    }

    /** Registers the texture under a Beam id; returns that id (keep it in a {@code var}). */
    public static Object register(String path, Tex tex) {
        var id = dev.xcrafttm.ddbeam.Ids.beam(path);
        register(id, tex);
        return id;
    }

    /** Registers the texture under an existing Beam id. */
    public static void register(Object id, Tex tex) {
        //#if MC >= 26.4
        Minecraft.getInstance().getTextureManager().registerProvider(
                (net.minecraft.resources.Identifier) id, new ExternalTextureProvider(tex.resources));
        //#elif MC >= 1.21.11
        Minecraft.getInstance().getTextureManager().register((net.minecraft.resources.Identifier) id, tex.texture);
        //#else
        Minecraft.getInstance().getTextureManager().register((net.minecraft.resources.ResourceLocation) id, tex.texture);
        //#endif
    }

    public static void release(Object id, Tex tex) {
        if (id != null) {
            //#if MC >= 1.21.11
            Minecraft.getInstance().getTextureManager().release((net.minecraft.resources.Identifier) id);
            //#else
            Minecraft.getInstance().getTextureManager().release((net.minecraft.resources.ResourceLocation) id);
            //#endif
        }
        // On 26.4+, ExternalTextureProvider does not own TextureResources; on < 1.20, TextureManager.release does not
        // close DynamicTexture's NativeImage; and if registration never completed (id == null), close directly.
        //#if MC >= 26.4 || MC < 1.20
        if (tex != null) tex.close();
        //#else
        if (id == null && tex != null) tex.close();
        //#endif
    }

    //#if MC >= 1.21.11 && MC < 26.4
    private static final class Linear extends DynamicTexture {
        Linear(int width, int height) {
            super(() -> "ddbeam", width, height, false);
            sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        }
    }
    //#endif
}
