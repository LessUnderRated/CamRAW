#version 300 es
// One mip level from the one above it (bound as the sampler's only level: base = max = the source level, so lod 0 here),
// each texel the exact mean of the source area it covers. glGenerateMipmap halves odd sizes by dropping or resampling
// rows / columns, so a single bright pixel (a street light, boosted 70x for its bokeh disc) could be missing from the
// coarse levels the bokeh gather reads its large discs from - a big out-of-focus light kept 5% of its energy at
// 1080 x 810 and all of it at 1024 x 768. Here every level keeps the frame's total light at any size.
precision highp float;
uniform mediump sampler2D uSrc;   // half precision, as the levels are stored; the coordinates stay in full
out vec4 o;

// overlap of the texel [q, q+1) with [a, b)
float ov(float q, float a, float b) { return max(0.0, min(q + 1.0, b) - max(q, a)); }

void main() {
    ivec2 si = textureSize(uSrc, 0);
    ivec2 di = max(si / 2, ivec2(1));
    vec2 sc = vec2(si) / vec2(di);                   // 2 .. <3 source texels per destination texel, per axis
    vec2 a = floor(gl_FragCoord.xy) * sc, b = a + sc;
    ivec2 q0 = ivec2(floor(a));
    mediump vec4 acc = vec4(0.0); mediump float ws = 0.0;
    for (int j = 0; j < 4; j++) {
        mediump float wy = ov(float(q0.y + j), a.y, b.y);
        if (wy <= 0.0) continue;
        for (int i = 0; i < 4; i++) {
            mediump float wx = ov(float(q0.x + i), a.x, b.x);
            if (wx <= 0.0) continue;
            acc += wx * wy * texelFetch(uSrc, min(q0 + ivec2(i, j), si - 1), 0);
            ws += wx * wy;
        }
    }
    o = acc / ws;
}
