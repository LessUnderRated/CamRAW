// Demosaic part 1, direction (RawDevelop.chroma): at the red and the blue site of each quad, the share of vertical
// variation (1 -> interpolate green along the row), from this row / column and the two next to it; within the noise
// both directions count the same. Out: (dir at R, dir at B).
uniform sampler2D uM;          // mosaic after highlight reconstruction (quad)
uniform vec2 uNoise;           // a, b
out vec4 o;
float at(int x, int y) {       // mirrored at the borders keeping the CFA phase
    if (x < 0) x = -x; if (y < 0) y = -y;
    if (x >= uSize.x) x = 2 * (uSize.x - 1) - x; if (y >= uSize.y) y = 2 * (uSize.y - 1) - y;
    return quadAt(uM, ivec2(x, y));
}
float stat(int x, int y, float gn) {
    float c0 = at(x, y);
    float v = abs(at(x, y - 1) - at(x, y + 1)) + abs(2.0 * c0 - at(x, y - 2) - at(x, y + 2)) +
        0.5 * (abs(at(x - 1, y - 1) - at(x - 1, y + 1)) + abs(at(x + 1, y - 1) - at(x + 1, y + 1)));
    float hh = abs(at(x - 1, y) - at(x + 1, y)) + abs(2.0 * c0 - at(x - 2, y) - at(x + 2, y)) +
        0.5 * (abs(at(x - 1, y - 1) - at(x + 1, y - 1)) + abs(at(x - 1, y + 1) - at(x + 1, y + 1)));
    float eps = 16.0 * gn * gn * (uNoise.x * max(c0 / gn, 0.0) + uNoise.y) + 1e-12;
    return (v * v + eps) / (v * v + hh * hh + 2.0 * eps);
}
void main() {
    ivec2 q = ivec2(gl_FragCoord.xy);
    float gn = gainsAtBlock(q >> 2).g;
    ivec2 r = 2 * q + siteOf(pOfColour(0)), b = 2 * q + siteOf(pOfColour(2));
    o = vec4(stat(r.x, r.y, gn), stat(b.x, b.y, gn), 0.0, 1.0);
}
