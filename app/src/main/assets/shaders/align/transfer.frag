// Coarse flow -> finer grid (BurstAlign.transfer): of 3 nearby coarse tiles' flows (scaled), the one whose L1 cost over
// this tile (uTs pixels at uStride) is lowest.
uniform sampler2D uSrc;        // coarse flow
uniform ivec2 uSrcN;           // its tiles
uniform sampler2D uRef;
uniform ivec2 uRefN;
uniform sampler2D uMov;
uniform ivec2 uMovN;
uniform int uTs;
uniform int uStride;
uniform float uRatio;
uniform float uScale;
uniform float uOff;
out vec4 o;
void main() {
    ivec2 t = ivec2(gl_FragCoord.xy); int s = t.x;
    float spacing = uRatio * float(uStride);
    float u = (float(s * uStride) - uOff) / spacing, v = (float(t.y * uStride) - uOff) / spacing;
    int left = int(floor(u)), top = int(floor(v));
    int nx = int(floor(u + 0.5)), ny = int(floor(v + 0.5));
    int ox = nx == left ? left + 1 : left; int oy = ny == top ? top + 1 : top;
    float bestE = 3.0e38; vec2 bd = vec2(0.0);
    for (int c = 0; c < 3; ++c) {
        int cx = clamp(c == 1 ? ox : nx, 0, uSrcN.x - 1), cy = clamp(c == 2 ? oy : ny, 0, uSrcN.y - 1);
        vec2 fd = texelFetch(uSrc, ivec2(cx, cy), 0).xy * uScale;
        int sdx = int(rnd(fd.x)), sdy = int(rnd(fd.y));
        float e = 0.0;
        for (int y = t.y * uStride; y < t.y * uStride + uTs; ++y) for (int x = s * uStride; x < s * uStride + uTs; ++x)
            e += abs(px(uRef, uRefN, x, y) - px(uMov, uMovN, x + sdx, y + sdy));
        if (e < bestE) { bestE = e; bd = fd; }
    }
    o = vec4(bd, 0.0, 1.0);
}
