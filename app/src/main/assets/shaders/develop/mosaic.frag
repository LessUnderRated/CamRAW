// Normalised, shading-corrected, white-balanced mosaic (RawDevelop.mosaic): min(share, 1) x gain, negatives kept.
out vec4 o;
void main() {
    ivec2 q = ivec2(gl_FragCoord.xy);
    vec4 r;
    for (int p = 0; p < 4; ++p) {
        ivec2 px = 2 * q + siteOf(p);
        float v = min(share(px), 1.0) * comp3(gainsAtPx(px), patOf(p));
        if (p == 0) r.x = v; else if (p == 1) r.y = v; else if (p == 2) r.z = v; else r.w = v;
    }
    o = r;
}
