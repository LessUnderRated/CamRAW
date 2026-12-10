// Highlight statistics per block of uBq x uBq quads (RawDevelop.hlStats, the per-block half): for each colour c, over
// quads whose c is not clipped, weighted by (share / CLIP_LO)^8: sum of weights and of log(c / u) for the other two
// colours u (where u is unclipped too). Out 0..2: colour R, G, B (w1, s1, w2, s2); out 3: (quads near clipping, quads
// past FADE_FIRST) - read back for the fill pyramid on the CPU.
layout(location = 0) out vec4 o0;
layout(location = 1) out vec4 o1;
layout(location = 2) out vec4 o2;
layout(location = 3) out vec4 o3;
uniform int uBq;
void main() {
    ivec2 b = ivec2(gl_FragCoord.xy);
    vec4 acc[3]; acc[0] = vec4(0.0); acc[1] = vec4(0.0); acc[2] = vec4(0.0);
    float n = 0.0, nb = 0.0;
    int qy1 = min(uQ.y, b.y * uBq + uBq), qx1 = min(uQ.x, b.x * uBq + uBq);
    for (int qy = b.y * uBq; qy < qy1; ++qy) for (int qx = b.x * uBq; qx < qx1; ++qx) {
        vec3 f = vec3(0.0), v = vec3(0.0);
        vec3 gq = gainsAtBlock(ivec2(qx, qy) >> 2);
        for (int p = 0; p < 4; ++p) {
            ivec2 px = 2 * ivec2(qx, qy) + siteOf(p); int c = patOf(p);
            float fr = share(px); float mv = min(fr, 1.0) * comp3(gq, c);
            if (c == 0) { f.x = max(f.x, fr); v.x += mv; } else if (c == 1) { f.y = max(f.y, fr); v.y += 0.5 * mv; } else { f.z = max(f.z, fr); v.z += mv; }
        }
        float fm = max(f.x, max(f.y, f.z));
        if (fm >= CLIP_LO) n += 1.0;
        if (fm >= FADE_FIRST) nb += 1.0;
        bvec3 ok = bvec3(f.x < CLIP_LO && v.x > 1e-4, f.y < CLIP_LO && v.y > 1e-4, f.z < CLIP_LO && v.z > 1e-4);
        vec3 l = log(max(v, vec3(1e-30)));
        for (int c = 0; c < 3; ++c) {
            if (!ok[c]) continue;
            float t = comp3(f, c) / CLIP_LO; float t2 = t * t; float t4 = t2 * t2; float wt = t4 * t4;
            if (wt < 1e-7) continue;
            int u1 = c == 0 ? 1 : 0; int u2 = c == 2 ? 1 : 2;
            float lc = comp3(l, c);
            if (ok[u1]) { acc[c].x += wt; acc[c].y += wt * (lc - comp3(l, u1)); }
            if (ok[u2]) { acc[c].z += wt; acc[c].w += wt * (lc - comp3(l, u2)); }
        }
    }
    o0 = acc[0]; o1 = acc[1]; o2 = acc[2]; o3 = vec4(n, nb, 0.0, 1.0);
}
