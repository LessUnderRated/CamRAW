// Chroma denoise, one level (RawDevelop.chroma): edge-avoiding a-trous 3x3 B-spline at spacing uS quads on the colour
// ratios; a neighbour counts only if its green and both ratios agree within the measured noise.
uniform sampler2D uC;          // (g, cr, cb)
uniform int uS;
uniform vec2 uNoise;
uniform float uCe;
uniform float uKy;             // 1 / KY^2
uniform float uKc;             // the level's colour tolerance factor
out vec4 o;
void main() {
    ivec2 q = ivec2(gl_FragCoord.xy);
    vec4 c0 = texelFetch(uC, q, 0); float g0 = c0.x;
    float tg[9]; float t1[9]; float t2[9]; float kw[9];
    float m1 = 0.0, m2 = 0.0; int k = 0;
    for (int dy = -1; dy <= 1; ++dy) for (int dx = -1; dx <= 1; ++dx) {
        vec4 t = texelFetch(uC, clamp(q + ivec2(dx, dy) * uS, ivec2(0), uQ - 1), 0);
        float w = (dx == 0 ? 2.0 : 1.0) * (dy == 0 ? 2.0 : 1.0);
        tg[k] = t.x; t1[k] = t.y; t2[k] = t.z; kw[k] = w; m1 += w * t.y; m2 += w * t.z; k++;
    }
    vec3 gq = gainsAtBlock(q >> 2);
    float gr = gq.r, gn = gq.g, gb = gq.b, na = uNoise.x, nb = uNoise.y, ce = uCe;
    float vg = gn * gn * (na * max(g0 / gn, 0.0) + nb);
    float vr = 0.53 * gr * gr * (na * max((g0 + m1) / gr, 0.0) + nb) + 0.34 * vg;
    float vb = 0.53 * gb * gb * (na * max((g0 + m2) / gb, 0.0) + nb) + 0.34 * vg;
    float gs = (max(g0, 0.0) + ce) * (max(g0, 0.0) + ce);
    float ig = uKy / (0.5 * vg), ir = uKc * gs / vr, ib = uKc * gs / vb;
    float sw = 0.0, s1 = 0.0, s2 = 0.0;
    for (int j = 0; j < 9; ++j) {
        float dg = tg[j] - g0; float xg = dg * dg * ig;
        float tgo = 1.0 - 0.25 * xg;
        if (tgo <= 0.0) continue;
        float d1 = t1[j] - c0.y, d2 = t2[j] - c0.z;
        float t = tgo - 0.25 * (d1 * d1 * ir + d2 * d2 * ib);
        if (t <= 0.0) continue;
        float b2 = t * t; float wt = b2 * b2 * kw[j];
        sw += wt; s1 += wt * t1[j]; s2 += wt * t2[j];
    }
    o = vec4(g0, s1 / sw, s2 / sw, 1.0);
}
