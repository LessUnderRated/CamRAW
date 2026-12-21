#version 300 es
// Pass 2a: max |CoC| per 8x8 tile.
precision highp float;
uniform mediump sampler2D uSrc;
uniform vec2 uSrcRes;
out vec4 o;
void main() {
    ivec2 t = ivec2(gl_FragCoord.xy) * 8;
    ivec2 lim = ivec2(uSrcRes) - 1;
    mediump float m = 0.0;
    for (int j = 0; j < 8; j++)
        for (int i = 0; i < 8; i++)
            m = max(m, abs(texelFetch(uSrc, min(t + ivec2(i, j), lim), 0).a));
    o = vec4(m);
}
