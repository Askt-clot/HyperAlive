package io.github.askt_clot.hyperalive;

import android.graphics.Canvas;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.RuntimeShader;

/** Softens only the widget artwork next to the moving notification edge. */
final class SceneWidgetOcclusionEdge {
    private static final float FEATHER_DP = 10f;
    private static final float BLUR_DP = 2f;
    private static final String SHADER =
            "uniform shader artwork;\n"
            + "uniform float edge;\n"
            + "uniform float feather;\n"
            + "uniform float blurRadius;\n"
            + "half4 main(float2 p) {\n"
            + "    if (p.y >= edge) return half4(0);\n"
            + "    if (p.y <= edge - feather) return artwork.eval(p);\n"
            + "    float f = smoothstep(edge - feather, edge, p.y);\n"
            + "    float r = f * blurRadius;\n"
            + "    half4 color = artwork.eval(p) * 0.25;\n"
            + "    color += (artwork.eval(p + float2(r, 0)) + artwork.eval(p - float2(r, 0))\n"
            + "            + artwork.eval(p + float2(0, r)) + artwork.eval(p - float2(0, r))) * 0.125;\n"
            + "    color += (artwork.eval(p + float2(r, r)) + artwork.eval(p - float2(r, r))\n"
            + "            + artwork.eval(p + float2(r, -r)) + artwork.eval(p - float2(r, -r))) * 0.0625;\n"
            + "    return color * half(1.0 - f);\n"
            + "}\n";

    private final RenderNode row = new RenderNode("Widget notification edge");
    private final RuntimeShader shader = new RuntimeShader(SHADER);
    private float lastEdge = Float.NaN;
    private float lastFeather = Float.NaN;
    private float lastBlurRadius = Float.NaN;

    Canvas begin(int width, float top, float bottom, float visibleBottom, float scale) {
        int origin = (int) Math.floor(top);
        row.setPosition(0, origin, width, (int) Math.ceil(bottom));
        float edge = visibleBottom - origin;
        float feather = Math.min(FEATHER_DP * scale, 2f * (bottom - visibleBottom));
        float blurRadius = Math.min(BLUR_DP * scale, feather * .5f);
        if (lastEdge != edge || lastFeather != feather || lastBlurRadius != blurRadius) {
            shader.setFloatUniform("edge", edge);
            shader.setFloatUniform("feather", feather);
            shader.setFloatUniform("blurRadius", blurRadius);
            row.setRenderEffect(RenderEffect.createRuntimeShaderEffect(shader, "artwork"));
            lastEdge = edge;
            lastFeather = feather;
            lastBlurRadius = blurRadius;
        }
        Canvas canvas = row.beginRecording();
        canvas.translate(0f, -origin);
        return canvas;
    }

    void draw(Canvas canvas) {
        row.endRecording();
        canvas.drawRenderNode(row);
    }
}
