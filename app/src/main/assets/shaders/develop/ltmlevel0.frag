// Local tone mapping, level 0 (RawDevelop.localToneMap): grey = the brightest channel after the colour matrix (quad
// mean, greens halved); the short (uGs) and long (uGl) exposures gamma-encoded, and the short one's share of the
// mid-tone weight (from the table of LTM_N + 1 entries, as the CPU indexes it). Out: (e1, e2, ws, grey).
uniform sampler2D uM;
uniform mat3 uCcm;             // camera RGB -> linear sRGB (column-major: uCcm * rgb)
uniform float uGs;
uniform float uGl;
#define LTM_N 1024.0
#define LTM_SIGMA 0.2
out vec4 o;
float wt(float e) { float k = floor(e * LTM_N) / LTM_N; return exp(-(k - 0.5) * (k - 0.5) / (2.0 * LTM_SIGMA * LTM_SIGMA)) + 1e-3; }
void main() {
    ivec2 q = ivec2(gl_FragCoord.xy);
    vec4 m4 = texelFetch(uM, q, 0);
    vec3 s = vec3(0.0);
    for (int p = 0; p < 4; ++p) {
        int c = patOf(p); float v = comp(m4, p) * (c == 1 ? 0.5 : 1.0);
        if (c == 0) s.x += v; else if (c == 1) s.y += v; else s.z += v;
    }
    vec3 l = uCcm * s;
    float grey = max(0.0, max(l.r, max(l.g, l.b)));
    float s1 = enc(grey * uGs), s2 = enc(grey * uGl);
    float w1 = wt(s1), w2 = wt(s2);
    o = vec4(s1, s2, w1 / (w1 + w2), grey);
}
