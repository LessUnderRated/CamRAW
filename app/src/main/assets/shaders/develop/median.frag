// False colour (RawDevelop.chroma): the colour ratios replaced by their 3x3 median per quad (edges repeated); green kept.
uniform sampler2D uC;          // (g, cr, cb)
out vec4 o;
#define S(a, b) { float t_ = min(a, b); b = max(a, b); a = t_; }
float med9(float v0, float v1, float v2, float v3, float v4, float v5, float v6, float v7, float v8) {
    // median of 9 (Paeth / Devillard's network)
    S(v1, v2); S(v4, v5); S(v7, v8); S(v0, v1); S(v3, v4); S(v6, v7); S(v1, v2); S(v4, v5); S(v7, v8);
    S(v0, v3); S(v5, v8); S(v4, v7); S(v3, v6); S(v1, v4); S(v2, v5); S(v4, v7); S(v4, v2); S(v6, v4); S(v4, v2);
    return v4;
}
void main() {
    ivec2 q = ivec2(gl_FragCoord.xy);
    vec4 c[9]; int k = 0;
    for (int j = -1; j <= 1; ++j) for (int i = -1; i <= 1; ++i) c[k++] = texelFetch(uC, clamp(q + ivec2(i, j), ivec2(0), uQ - 1), 0);
    float r = med9(c[0].y, c[1].y, c[2].y, c[3].y, c[4].y, c[5].y, c[6].y, c[7].y, c[8].y);
    float b = med9(c[0].z, c[1].z, c[2].z, c[3].z, c[4].z, c[5].z, c[6].z, c[7].z, c[8].z);
    o = vec4(c[4].x, r, b, 1.0);
}
