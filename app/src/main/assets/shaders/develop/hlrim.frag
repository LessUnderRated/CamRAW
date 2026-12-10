// Rim of a blown area (RawDevelop.highlights, last step): a fully clipped sample still at its own clip level, with
// clipped same-colour neighbours brighter than it, is lifted to the brightest of them (border quads left as they are).
uniform sampler2D uM;
out vec4 o;
void main() {
    ivec2 q = ivec2(gl_FragCoord.xy);
    vec4 r = texelFetch(uM, q, 0);
    if (q.x < 1 || q.y < 1 || q.x >= uQ.x - 1 || q.y >= uQ.y - 1) { o = r; return; }
    for (int p = 0; p < 4; ++p) {
        ivec2 px = 2 * q + siteOf(p);
        if (share(px) < CLIP_HI) continue;
        float mx = 0.0;
        for (int dy = -2; dy <= 2; dy += 2) for (int dx = -2; dx <= 2; dx += 2) {
            if (dx == 0 && dy == 0) continue;
            ivec2 j = px + ivec2(dx, dy);
            if (share(j) >= CLIP_HI) mx = max(mx, quadAt(uM, j));
        }
        float m = comp(r, p);
        if (mx * 0.8 > m) { if (p == 0) r.x = mx; else if (p == 1) r.y = mx; else if (p == 2) r.z = mx; else r.w = mx; }
    }
    o = r;
}
