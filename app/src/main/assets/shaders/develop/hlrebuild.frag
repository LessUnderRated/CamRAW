// Highlight reconstruction per quad (RawDevelop.highlights, second half): clipped channels rebuilt from the colour-ratio
// field (uFW / uFS: per block of uBq quads, 6 values each, laid out (x * 6 + k, y)) and the frame-wide statistic uGlob,
// then the roll-off to neutral where two channels are up at the top of the range.
uniform sampler2D uM;          // mosaic (quad)
uniform sampler2D uFW;
uniform sampler2D uFS;
uniform ivec2 uGW;             // gw, gh
uniform int uBq;
uniform vec4 uGlob4[48];       // 3 x 32 bins x (weight, weighted log ratio)
#define GBINS 32
#define FILL 0.5
#define GLOBAL_MIN 20.0
out vec4 o;
float glob(int k) { vec4 v = uGlob4[k >> 2]; int j = k & 3; return j == 0 ? v.x : j == 1 ? v.y : j == 2 ? v.z : v.w; }
float clipW(float f) { float t = clamp((f - CLIP_LO) / (CLIP_HI - CLIP_LO), 0.0, 1.0); return t * t * (3.0 - 2.0 * t); }
float gbin(float t) { return clamp((t + 2.0) * (float(GBINS) / 4.0), 0.0, float(GBINS) - 1.0); }
float fld(sampler2D t, int x, int y, int k) { return texelFetch(t, ivec2(x * 6 + k, y), 0).r; }
void main() {
    ivec2 q = ivec2(gl_FragCoord.xy);
    vec4 m4 = texelFetch(uM, q, 0);
    float ws[4]; float vs[4];
    bool any = false;
    for (int p = 0; p < 4; ++p) { float f = share(2 * q + siteOf(p)); ws[p] = clipW(f); if (f >= FADE_FIRST) any = true; vs[p] = comp(m4, p); }
    if (!any) { o = m4; return; }
    vec3 v = vec3(0.0), rs = vec3(0.0), kc = vec3(1.0);
    for (int p = 0; p < 4; ++p) {
        int c = patOf(p); float r = 1.0 - ws[p] + 1e-3;
        if (c == 0) { v.x += r * vs[p]; rs.x += r; kc.x = min(kc.x, ws[p]); }
        else if (c == 1) { v.y += r * vs[p]; rs.y += r; kc.y = min(kc.y, ws[p]); }
        else { v.z += r * vs[p]; rs.z += r; kc.z = min(kc.z, ws[p]); }
    }
    v /= rs;
    float gx = clamp((float(q.x) + 0.5) / float(uBq) - 0.5, 0.0, float(uGW.x) - 1.0);
    float gy = clamp((float(q.y) + 0.5) / float(uBq) - 0.5, 0.0, float(uGW.y) - 1.0);
    int x0 = int(gx), y0 = int(gy); int x1 = min(uGW.x - 1, x0 + 1), y1 = min(uGW.y - 1, y0 + 1);
    float fx = gx - float(x0), fy = gy - float(y0);
    vec3 est;
    for (int c = 0; c < 3; ++c) {
        int u1 = c == 0 ? 1 : 0; int u2 = c == 2 ? 1 : 2;
        float k1 = comp3(kc, u1), k2 = comp3(kc, u2);
        float r1 = 1.0 - k1 + 1e-3, r2 = 1.0 - k2 + 1e-3;
        float a1 = max(comp3(v, u1), 1e-5), a2 = max(comp3(v, u2), 1e-5);
        float p1 = 0.0, p2 = 0.0, pc = 0.0;
        if (k1 < 1.0 && k2 < 1.0) {
            float t = log(a1 / a2); float gb = gbin(t) - 0.5;
            int b0 = clamp(int(gb), 0, GBINS - 1); int b1 = min(GBINS - 1, b0 + 1); float bf = clamp(gb - float(b0), 0.0, 1.0);
            float wg = glob((c * GBINS + b0) * 2) * (1.0 - bf) + glob((c * GBINS + b1) * 2) * bf;
            float sg = glob((c * GBINS + b0) * 2 + 1) * (1.0 - bf) + glob((c * GBINS + b1) * 2 + 1) * bf;
            if (wg > 0.0) { p1 = sg / wg; p2 = p1 + t; pc = (1.0 - k1) * (1.0 - k2) * wg / (wg + GLOBAL_MIN); }
        }
        float rho[2];
        for (int j = 0; j < 2; ++j) {
            int k = c * 2 + j;
            float bs = (fld(uFS, x0, y0, k) * (1.0 - fx) + fld(uFS, x1, y0, k) * fx) * (1.0 - fy) + (fld(uFS, x0, y1, k) * (1.0 - fx) + fld(uFS, x1, y1, k) * fx) * fy;
            float bw = (fld(uFW, x0, y0, k) * (1.0 - fx) + fld(uFW, x1, y0, k) * fx) * (1.0 - fy) + (fld(uFW, x0, y1, k) * (1.0 - fx) + fld(uFW, x1, y1, k) * fx) * fy;
            rho[j] = (bs + FILL * pc * (j == 0 ? p1 : p2)) / (bw + FILL);
        }
        float fromRatio = exp((r1 * (log(a1) + rho[0]) + r2 * (log(a2) + rho[1])) / (r1 + r2));
        float cr = (r1 * pow(a1, 1.0 / 3.0) + r2 * pow(a2, 1.0 / 3.0)) / (r1 + r2);
        float e = max(fromRatio, cr * cr * cr);
        if (c == 0) est.x = e; else if (c == 1) est.y = e; else est.z = e;
    }
    float nv[4]; float top = 0.0;
    for (int p = 0; p < 4; ++p) { nv[p] = vs[p] + ws[p] * max(0.0, comp3(est, patOf(p)) - vs[p]); top = max(top, nv[p]); }
    vec3 sh = vec3(0.0);
    for (int dy = -1; dy <= 1; ++dy) for (int dx = -1; dx <= 1; ++dx) {
        ivec2 j0 = 2 * clamp(q + ivec2(dx, dy), ivec2(0), uQ - 1);
        for (int p = 0; p < 4; ++p) {
            int c = patOf(p); float s = min(share(j0 + siteOf(p)), 1.0) * (c == 1 ? 0.5 / 9.0 : 1.0 / 9.0);
            if (c == 0) sh.x += s; else if (c == 1) sh.y += s; else sh.z += s;
        }
    }
    float first = max(sh.x, max(sh.y, sh.z)); float second = sh.x + sh.y + sh.z - first - min(sh.x, min(sh.y, sh.z));
    float t1 = clamp((first - FADE_FIRST) / (CLIP_HI - FADE_FIRST), 0.0, 1.0); float t2 = clamp((second - FADE_SECOND) / (CLIP_HI - FADE_SECOND), 0.0, 1.0);
    float fade = t1 * t1 * (3.0 - 2.0 * t1) * t2 * t2 * (3.0 - 2.0 * t2);
    o = vec4(nv[0] + fade * (top - nv[0]), nv[1] + fade * (top - nv[1]), nv[2] + fade * (top - nv[2]), nv[3] + fade * (top - nv[3]));
}
