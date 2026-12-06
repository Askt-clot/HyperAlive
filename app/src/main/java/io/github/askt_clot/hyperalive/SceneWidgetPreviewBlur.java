package io.github.askt_clot.hyperalive;

import android.content.Context;
import android.opengl.GLES30;
import android.util.Log;

import java.io.IOException;

/** Blurs a strip of the current wallpaper framebuffer before the preview presents it. */
final class SceneWidgetPreviewBlur implements AutoCloseable {
    private static final int SAMPLE_DIVISOR = 4;
    // Match the radius-to-sigma conversion used by the static preview's RenderEffect.
    private static final float BLUR_SIGMA = SceneWidgetBlur.BLUR_RADIUS_PX * 0.57735f + 0.5f;

    private final Context context;
    private final GaussianBlur gaussian = new GaussianBlur();
    private final int[] textures;
    private final int[] framebuffers;
    private AssetGl composite;
    private int sourceWidth, sourceHeight, sampledStripHeight, sampleWidth, sampleHeight;
    private boolean checkCopy;
    private boolean unavailable;

    SceneWidgetPreviewBlur(Context context) {
        this.context = context;
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        int[] sampleBuffers = new int[1];
        GLES30.glGetIntegerv(GLES30.GL_SAMPLE_BUFFERS, sampleBuffers, 0);
        int targets = sampleBuffers[0] > 0 ? 2 : 1;
        textures = new int[targets];
        framebuffers = new int[targets];
    }

    boolean draw(SceneWidgetView.Layout row, int width, int height) {
        if (unavailable || width <= 0 || height <= 0 || row.screenWidth <= 0) return false;

        float surfaceScaleX = (float) width / row.width;
        float surfaceScaleY = (float) height / row.height;
        float sigma = BLUR_SIGMA * width / row.screenWidth;
        int padding = (int) Math.ceil(3f * sigma);
        float top = height - row.top * surfaceScaleY;
        float bottom = top - SceneWidgetArtwork.HEIGHT * row.scale * surfaceScaleY;
        int stripBottom = Math.max(0, (int) Math.floor(bottom) - padding);
        int stripTop = Math.min(height, (int) Math.ceil(top) + padding);
        int stripHeight = stripTop - stripBottom;
        if (stripHeight <= 0 || !ensure(width, height, stripHeight)) return false;

        GLES30.glDisable(GLES30.GL_SCISSOR_TEST);
        GLES30.glDisable(GLES30.GL_DEPTH_TEST);
        GLES30.glDisable(GLES30.GL_CULL_FACE);
        GLES30.glDisable(GLES30.GL_BLEND);
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, 0);
        if (framebuffers.length == 2) {
            // GLES requires identical source and destination bounds for a multisample resolve.
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, framebuffers[1]);
            GLES30.glBlitFramebuffer(0, stripBottom, width, stripTop, 0, stripBottom, width, stripTop,
                    GLES30.GL_COLOR_BUFFER_BIT, GLES30.GL_NEAREST);
            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, framebuffers[1]);
        }
        GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, framebuffers[0]);
        GLES30.glBlitFramebuffer(0, stripBottom, width, stripTop, 0, 0, sampleWidth, sampleHeight,
                GLES30.GL_COLOR_BUFFER_BIT, GLES30.GL_LINEAR);
        if (checkCopy) {
            checkCopy = false;
            int error = GLES30.glGetError();
            if (error != GLES30.GL_NO_ERROR) {
                Log.w(Root.TAG, "Cannot copy widget preview framebuffer: 0x" + Integer.toHexString(error));
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
                unavailable = true;
                close();
                return false;
            }
        }

        GLES30.glBindVertexArray(0);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0);
        int blurred = gaussian.blur(textures[0], sigma * sampleWidth / width);

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        GLES30.glViewport(0, 0, width, height);
        GLES30.glEnable(GLES30.GL_BLEND);
        GLES30.glBlendFuncSeparate(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA,
                GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA);
        composite.use();
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blurred);
        GLES30.glUniform1i(composite.at("uBlur"), 0);
        GLES30.glUniform2f(composite.at("uSurfaceSize"), width, height);
        GLES30.glUniform2f(composite.at("uStrip"), stripBottom, stripHeight);
        float left = row.left;
        for (SceneWidgets.Item item : row.items) {
            float itemWidth = SceneWidgetArtwork.width(item) * row.scale;
            GLES30.glUniform4f(composite.at("uBounds"), left * surfaceScaleX, bottom,
                    (left + itemWidth) * surfaceScaleX, top);
            composite.f("uCorner", SceneWidgetArtwork.cornerRadius(item) * row.scale * surfaceScaleX);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4);
            left += itemWidth + SceneWidgetArtwork.GAP * row.scale;
        }
        GLES30.glDisable(GLES30.GL_BLEND);
        return true;
    }

    private boolean ensure(int width, int height, int stripHeight) {
        boolean surfaceChanged = sourceWidth != width || sourceHeight != height;
        if (!surfaceChanged && sampledStripHeight == stripHeight) return true;
        try {
            if (composite == null) {
                composite = new AssetGl(context.getAssets(), "shader/blur/widget_vertex.glsl",
                        "shader/blur/widget_frag.glsl");
                GLES30.glGenTextures(textures.length, textures, 0);
                GLES30.glGenFramebuffers(framebuffers.length, framebuffers, 0);
            }
            sampleWidth = Math.max(1, width / SAMPLE_DIVISOR);
            sampleHeight = Math.max(1, stripHeight / SAMPLE_DIVISOR);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            int targetCount = surfaceChanged ? textures.length : 1;
            for (int i = 0; i < targetCount; i++) {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textures[i]);
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
                GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
                        i == 0 ? sampleWidth : width, i == 0 ? sampleHeight : height, 0,
                        GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null);
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffers[i]);
                GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                        GLES30.GL_TEXTURE_2D, textures[i], 0);
                if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                    throw new IOException("Incomplete widget preview framebuffer");
                }
            }
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
            gaussian.ensure(context, sampleWidth, sampleHeight);
            if (!gaussian.ready()) throw new IOException("Widget preview blur unavailable");
            sourceWidth = width;
            sourceHeight = height;
            sampledStripHeight = stripHeight;
            checkCopy = true;
            return true;
        } catch (IOException error) {
            Log.w(Root.TAG, "Lockscreen widget preview blur unavailable", error);
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
            unavailable = true;
            close();
            return false;
        }
    }

    @Override
    public void close() {
        gaussian.release();
        if (composite != null) {
            composite.close();
            composite = null;
        }
        GLES30.glDeleteTextures(textures.length, textures, 0);
        GLES30.glDeleteFramebuffers(framebuffers.length, framebuffers, 0);
        for (int i = 0; i < textures.length; i++) {
            textures[i] = 0;
            framebuffers[i] = 0;
        }
    }
}
