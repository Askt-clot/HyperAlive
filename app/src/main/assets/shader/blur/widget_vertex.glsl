#version 300 es
precision highp float;

uniform vec2 uSurfaceSize;
uniform vec4 uBounds;

void main() {
    vec2 corner = vec2(float(gl_VertexID & 1), float(gl_VertexID >> 1));
    vec2 pixel = mix(uBounds.xy, uBounds.zw, corner);
    gl_Position = vec4(pixel / uSurfaceSize * 2.0 - 1.0, 0.0, 1.0);
}
