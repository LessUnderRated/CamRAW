// Unblocker (BurstAlign.unblocker) step 2, per 8x8-pixel tile: how much finer the reference's green texture is than
// at half resolution (noise taken out), as the score the robustness is capped by where tiles move apart.
uniform int uLayer;
uniform highp sampler2D uLr;     // half-resolution green, blurred (step 1)
uniform vec2 uNoiseAB;           // variance = a * x + b
uniform vec3 uTSF;               // t, s, fallback
out vec4 o;
float v(int x, int y) {
    x = clamp(x, 0, uRawSize.x - 1); y = clamp(y, 0, uRawSize.y - 1);
    int q = (y & 1) * 2 + (x & 1);
    return (float(texelFetch(uRaw, ivec3(x, y, uLayer), 0).r) - uBlack[q]) / max(1.0, uWhite - uBlack[q]);
}
float gAt(int x, int y) { return uCh[(y & 1) * 2 + (x & 1)] == 1 ? v(x, y) : 0.25 * (v(x - 1, y) + v(x + 1, y) + v(x, y - 1) + v(x, y + 1)); }
void main() {
    ivec2 t = ivec2(gl_FragCoord.xy);
    float s1 = 0.0, s2 = 0.0;
    for (int y = 0; y < 8; ++y) for (int x = 0; x < 8; ++x) { float g = gAt(t.x * 8 + x, t.y * 8 + y); s1 += g; s2 += g * g; }
    float mean = s1 / 64.0;
    float fine = sqrt(max(0.0, s2 / 64.0 - mean * mean));
    fine = max(0.0, fine - sqrt(max(0.0, uNoiseAB.y + mean * uNoiseAB.x)));
    float c1 = 0.0, c2 = 0.0;
    for (int y = 0; y < 4; ++y) for (int x = 0; x < 4; ++x) { float g = texelFetch(uLr, min(ivec2(t.x * 4 + x, t.y * 4 + y), uQuadSize - 1), 0).r; c1 += g; c2 += g * g; }
    float cm = c1 / 16.0; float coarse = sqrt(max(0.0, c2 / 16.0 - cm * cm));
    float sc = coarse != 0.0 ? clamp(uTSF.z * fine / coarse / uTSF.y - uTSF.x, 0.0, 1.0) : (fine > 0.0 ? uTSF.z : 0.0);
    o = vec4(sc, 0.0, 0.0, 1.0);
}
