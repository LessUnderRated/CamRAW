// Demosaic part 1 (RawDevelop.chroma): green at the red / blue sites (edge-directed, the more decided of this site and
// its diagonal neighbours), the colour differences, the merged burst's measured colours where nothing clipped, then
// the differences as ratios to green. Out 0: (quad green, R ratio, B ratio); out 1: the full green plane (quad).
uniform sampler2D uM;
uniform sampler2D uDir;        // (dir at R, dir at B) per quad
uniform highp usampler2DArray uRgb;   // merged burst: R, G, B planes (raw levels, same black / white), when uMerged
uniform int uMerged;
uniform float uCe;
#define HL 0.9
layout(location = 0) out vec4 o0;
layout(location = 1) out vec4 o1;
float at(int x, int y) {
    if (x < 0) x = -x; if (y < 0) y = -y;
    if (x >= uSize.x) x = 2 * (uSize.x - 1) - x; if (y >= uSize.y) y = 2 * (uSize.y - 1) - y;
    return quadAt(uM, ivec2(x, y));
}
float dirAt(int x, int y) {
    int xx = x < 0 ? x + 2 : x >= uSize.x ? x - 2 : x; int yy = y < 0 ? y + 2 : y >= uSize.y ? y - 2 : y;
    vec4 d = texelFetch(uDir, ivec2(min(uQ.x - 1, xx / 2), min(uQ.y - 1, yy / 2)), 0);
    return patOf(phase(ivec2(xx, yy))) == 0 ? d.x : d.y;
}
float greenAt(int x, int y) {
    float c0 = at(x, y);
    float a = at(x - 1, y), b = at(x + 1, y), c = at(x, y - 1), d = at(x, y + 1);
    float lh = 2.0 * c0 - at(x - 2, y) - at(x + 2, y), lv = 2.0 * c0 - at(x, y - 2) - at(x, y + 2);
    float dc = dirAt(x, y);
    float dn = 0.25 * (dirAt(x - 1, y - 1) + dirAt(x + 1, y - 1) + dirAt(x - 1, y + 1) + dirAt(x + 1, y + 1));
    float dd = abs(0.5 - dc) < abs(0.5 - dn) ? dn : dc;
    float v = dd * (0.5 * (a + b) + 0.25 * lh) + (1.0 - dd) * (0.5 * (c + d) + 0.25 * lv);
    if (c0 > HL || a + b + c + d > 4.0 * HL) v = clamp(v, min(min(a, b), min(c, d)), max(max(a, b), max(c, d)));
    return v;
}
void main() {
    ivec2 q = ivec2(gl_FragCoord.xy);
    int pr = pOfColour(0), pb = pOfColour(2), p1 = pOfColour(1), p2 = lastPOfColour(1);
    vec4 m4 = texelFetch(uM, q, 0);
    ivec2 rs = 2 * q + siteOf(pr), bs = 2 * q + siteOf(pb);
    float g = 0.5 * (comp(m4, p1) + comp(m4, p2));
    float cr = comp(m4, pr) - greenAt(rs.x, rs.y);
    float cb = comp(m4, pb) - greenAt(bs.x, bs.y);
    vec4 gp = m4;                         // green plane: the measured greens, red / blue sites minus their difference
    for (int p = 0; p < 4; ++p) {
        float v = comp(m4, p) - (p == pr ? cr : p == pb ? cb : 0.0);
        if (p == 0) gp.x = v; else if (p == 1) gp.y = v; else if (p == 2) gp.z = v; else gp.w = v;
    }
    if (uMerged == 1) {
        // the measured colours up to where the highlight reconstruction starts to act, then blended over to the
        // reconstructed mosaic (RawDevelop.mergedWeight)
        float top = 0.0;
        for (int p = 0; p < 4; ++p) top = max(top, share(2 * q + siteOf(p)));
        float mt = clamp((CLIP_LO - top) / (CLIP_LO - FADE_FIRST), 0.0, 1.0);
        float mw = mt * mt * (3.0 - 2.0 * mt);
        if (mw > 0.0) {
            vec4 gm = vec4(0.0);
            vec3 gq = gainsAtBlock(q >> 2);
            int iR = pOfColour(0), iG = pOfColour(1), iB = pOfColour(2);
            float sg = 0.0, sr = 0.0, sb = 0.0;
            for (int p = 0; p < 4; ++p) {
                ivec2 px = 2 * q + siteOf(p);
                float gv = min((float(texelFetch(uRgb, ivec3(px, 1), 0).r) - comp(uBlack, iG)) * comp(uScale, iG), 1.0) * gq.g;
                float rv = min((float(texelFetch(uRgb, ivec3(px, 0), 0).r) - comp(uBlack, iR)) * comp(uScale, iR), 1.0) * gq.r;
                float bv = min((float(texelFetch(uRgb, ivec3(px, 2), 0).r) - comp(uBlack, iB)) * comp(uScale, iB), 1.0) * gq.b;
                if (p == 0) gm.x = gv; else if (p == 1) gm.y = gv; else if (p == 2) gm.z = gv; else gm.w = gv;
                sg += gv; sr += rv - gv; sb += bv - gv;
            }
            gp = mix(gp, gm, mw); g = mix(g, 0.25 * sg, mw); cr = mix(cr, 0.25 * sr, mw); cb = mix(cb, 0.25 * sb, mw);
        }
    }
    cr /= max(comp(gp, pr), 0.0) + uCe; cb /= max(comp(gp, pb), 0.0) + uCe;
    cr = clamp(cr, -3e4, 3e4); cb = clamp(cb, -3e4, 3e4);      // half-float target
    o0 = vec4(g, cr, cb, 1.0);
    o1 = gp;
}
