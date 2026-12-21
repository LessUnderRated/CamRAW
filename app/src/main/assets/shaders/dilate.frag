#version 300 es
// Pass 2b: separable max-dilation of the tile map so every pixel knows the largest blur that can reach it.
precision highp float;
uniform mediump sampler2D uSrc;
uniform vec2 uRes;
uniform vec2 uDir;     // (1,0) or (0,1)
uniform int uRadius;   // tiles
out vec4 o;
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    ivec2 lim = ivec2(uRes) - 1;
    ivec2 d = ivec2(uDir);
    mediump float m = 0.0;
    for (int k = -uRadius; k <= uRadius; k++)
        m = max(m, texelFetch(uSrc, clamp(p + d * k, ivec2(0), lim), 0).r);
    o = vec4(m);
}
