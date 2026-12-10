// 3x3 median of the flow, per component (BurstAlign.median3), borders clamped.
uniform sampler2D uSrc;
uniform ivec2 uN;
out vec4 o;
#define S(a, b) { float t_ = min(a, b); b = max(a, b); a = t_; }
float med9(float v0, float v1, float v2, float v3, float v4, float v5, float v6, float v7, float v8) {
    S(v1, v2); S(v4, v5); S(v7, v8); S(v0, v1); S(v3, v4); S(v6, v7); S(v1, v2); S(v4, v5); S(v7, v8);
    S(v0, v3); S(v5, v8); S(v4, v7); S(v3, v6); S(v1, v4); S(v2, v5); S(v4, v7); S(v4, v2); S(v6, v4); S(v4, v2);
    return v4;
}
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    vec2 c[9]; int k = 0;
    for (int j = -1; j <= 1; ++j) for (int i = -1; i <= 1; ++i) c[k++] = texelFetch(uSrc, clamp(p + ivec2(i, j), ivec2(0), uN - 1), 0).xy;
    o = vec4(med9(c[0].x, c[1].x, c[2].x, c[3].x, c[4].x, c[5].x, c[6].x, c[7].x, c[8].x),
             med9(c[0].y, c[1].y, c[2].y, c[3].y, c[4].y, c[5].y, c[6].y, c[7].y, c[8].y), 0.0, 1.0);
}
