#version 300 es
// The Ultra HDR gain map at quarter size (the spec's usual scale): the mean of each 4 x 4 block of the full-size one.
precision mediump float;
uniform mediump sampler2D uSrc;
out vec4 o;
void main() {
    ivec2 b = ivec2(gl_FragCoord.xy) * 4, lim = textureSize(uSrc, 0) - 1;
    float s = 0.0;
    for (int j = 0; j < 4; j++) for (int i = 0; i < 4; i++) s += texelFetch(uSrc, min(b + ivec2(i, j), lim), 0).r;
    o = vec4(s / 16.0);
}
