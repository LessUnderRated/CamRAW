// Block matching (BurstAlign.blockMatch): per tile of uTs x uTs reference pixels, every offset within uR of the
// initial flow (rounded), L1 or L2 cost; the moving frame clamped at its borders. Out (dx, dy, cost).
uniform sampler2D uRef;
uniform sampler2D uMov;
uniform ivec2 uMovN;
uniform sampler2D uInit;       // flow per tile
uniform int uTs;
uniform int uR;
uniform int uL2;
out vec4 o;
void main() {
    ivec2 t = ivec2(gl_FragCoord.xy);
    vec2 init = texelFetch(uInit, t, 0).xy;
    int cx = int(rnd(init.x)), cy = int(rnd(init.y));
    float best = 3.0e38; int bx = 0, by = 0;
    for (int sy = -uR; sy <= uR; ++sy) for (int sx = -uR; sx <= uR; ++sx) {
        float e = 0.0;
        for (int y = t.y * uTs; y < (t.y + 1) * uTs; ++y) {
            int my = clamp(y + cy + sy, 0, uMovN.y - 1);
            for (int x = t.x * uTs; x < (t.x + 1) * uTs; ++x) {
                float d = texelFetch(uRef, ivec2(x, y), 0).r - texelFetch(uMov, ivec2(clamp(x + cx + sx, 0, uMovN.x - 1), my), 0).r;
                e += uL2 == 1 ? d * d : abs(d);
            }
        }
        if (e < best) { best = e; bx = sx; by = sy; }
    }
    o = vec4(float(cx + bx), float(cy + by), best, 1.0);
}
