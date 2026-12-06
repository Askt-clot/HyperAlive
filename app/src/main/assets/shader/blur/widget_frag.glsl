#version 300 es
precision highp float;
precision highp int;

uniform sampler2D uBlur;
uniform vec2 uSurfaceSize;
uniform vec2 uStrip;
uniform vec4 uBounds;
uniform float uCorner;
out vec4 outColor;

void main() {
    vec2 pixel = gl_FragCoord.xy;
    vec2 center = (uBounds.xy + uBounds.zw) * 0.5;
    vec2 halfSize = (uBounds.zw - uBounds.xy) * 0.5;
    float radius = min(uCorner, min(halfSize.x, halfSize.y));
    vec2 edge = abs(pixel - center) - halfSize + radius;
    float distance = length(max(edge, 0.0)) + min(max(edge.x, edge.y), 0.0) - radius;
    float coverage = 1.0 - smoothstep(-0.5, 0.5, distance);
    vec2 uv = vec2(pixel.x / uSurfaceSize.x, (pixel.y - uStrip.x) / uStrip.y);
    vec3 color = texture(uBlur, uv).rgb;

    // Keep grain fixed in screen pixels while the wallpaper animates beneath it.
    uvec2 texel = uvec2(pixel);
    uint hash = (texel.x * 1664525u + texel.y * 1013904223u);
    hash = (hash ^ (hash >> 16u)) * 2246822519u;
    float grain = (float((hash ^ (hash >> 13u)) % 13u) - 6.0) / 255.0;
    outColor = vec4(mix(color, vec3(step(0.0, grain)), abs(grain)), coverage);
}
