// PHONE LOOK on the GPU (GpuLook.kt; PhoneLook.build is the same on the CPU, tools/harness/look.html compares the two):
// registration of the phone's JPEG to the develop by normalised cross-correlation, then their difference per cell.
precision highp float;
precision highp int;
precision highp sampler2D;
uniform ivec2 uG;              // develop cells: gw, gh
uniform ivec2 uB;              // JPEG cells: bw, bh

/** Develop cell -> JPEG grid position under fit p = (scale, radial, shift x, shift y) (PhoneLook.map). */
vec2 mapTo(vec2 c, vec4 p) {
    vec2 g = vec2(uG), b = vec2(uB); float rd = 0.5 * length(g);
    vec2 q = (c + 0.5 - 0.5 * g) / rd; float m = p.x * (1.0 + p.y * dot(q, q));
    return 0.5 * b + (q * m + p.zw) * rd * b / g - 0.5;
}
vec4 bilin(sampler2D t, vec2 x) {
    x = clamp(x, vec2(0.0), vec2(uB) - 1.001); ivec2 a = ivec2(x); vec2 f = x - vec2(a);
    return mix(mix(texelFetch(t, a, 0), texelFetch(t, a + ivec2(1, 0), 0), f.x), mix(texelFetch(t, a + ivec2(0, 1), 0), texelFetch(t, a + 1, 0), f.x), f.y);
}
