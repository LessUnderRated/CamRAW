// Unblocker (BurstAlign.unblocker) step 1: green at full resolution (measured at green sites, the mean of the 4
// neighbours elsewhere), as its 2x2 mean per quad. uPass 1: that, [1,2,1]-blurred on both axes (uSrc = pass 0).
uniform int uLayer;
uniform int uPass;
uniform highp sampler2D uSrc;
out vec4 o;
float v(int x, int y) {
    x = clamp(x, 0, uRawSize.x - 1); y = clamp(y, 0, uRawSize.y - 1);
    int q = (y & 1) * 2 + (x & 1);
    return (float(texelFetch(uRaw, ivec3(x, y, uLayer), 0).r) - uBlack[q]) / max(1.0, uWhite - uBlack[q]);
}
float gAt(int x, int y) { return uCh[(y & 1) * 2 + (x & 1)] == 1 ? v(x, y) : 0.25 * (v(x - 1, y) + v(x + 1, y) + v(x, y - 1) + v(x, y + 1)); }
void main() {
    ivec2 q = ivec2(gl_FragCoord.xy);
    if (uPass == 0) { int x = 2 * q.x, y = 2 * q.y; o = vec4(0.25 * (gAt(x, y) + gAt(x + 1, y) + gAt(x, y + 1) + gAt(x + 1, y + 1)), 0.0, 0.0, 1.0); return; }
    ivec2 n = uQuadSize;
    float t[3];
    for (int j = -1; j <= 1; ++j) { int y = clamp(q.y + j, 0, n.y - 1);
        t[j + 1] = 0.25 * texelFetch(uSrc, ivec2(max(0, q.x - 1), y), 0).r + 0.5 * texelFetch(uSrc, ivec2(q.x, y), 0).r + 0.25 * texelFetch(uSrc, ivec2(min(n.x - 1, q.x + 1), y), 0).r; }
    o = vec4(0.25 * t[0] + 0.5 * t[1] + 0.25 * t[2], 0.0, 0.0, 1.0);
}
