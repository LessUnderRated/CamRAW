// Kernel shape per quad of the reference (their computePrecisionMatrices): structure tensor of the square-rooted luma,
// Wiener-shrunk by the noise; along edges the kernel stretches, across them it shrinks, in flat areas it widens to
// denoise. Output the inverse covariance (xx, yy, xy) for the fusion. RGBA16F at quad resolution.
uniform int uLayer;
uniform vec4 uP1;    // 1/sigma_shrink, 1/sigma_stretch, D_th, 1/sigma_detail
uniform vec4 uP2;    // 1/sigma_blur, 1/D_tr
out vec4 o;
void main() {
    ivec2 q0 = ivec2(gl_FragCoord.xy); ivec2 qmax = uQuadSize - 1;
    float luma[9];
    float meanL = 0.0, gd = 0.0;
    for (int y = -1; y <= 1; ++y) for (int x = -1; x <= 1; ++x) {
        ivec2 q = clamp(q0 + ivec2(x, y), ivec2(0), qmax) * 2;
        vec4 s = sqrt(max(vec4(0.0), vec4(rawAt(q + uOffR, uLayer), rawAt(q + uOffG1, uLayer), rawAt(q + uOffG2, uLayer), rawAt(q + uOffB, uLayer))));
        float l = 0.25 * (s.x + s.y + s.z + s.w);
        luma[(y + 1) * 3 + x + 1] = l;
        float w = (x == 0 ? 2.0 : 1.0) * (y == 0 ? 2.0 : 1.0) / 16.0;
        meanL += w * l; gd += abs(s.y - s.z) * w;
    }
    float tne = 0.0, tse = 0.0, tnese = 0.0;
    for (int y = 0; y <= 1; ++y) for (int x = 0; x <= 1; ++x) {
        float gne = luma[y * 3 + x + 1] - luma[(y + 1) * 3 + x];
        float gse = luma[(y + 1) * 3 + x + 1] - luma[y * 3 + x];
        tne += gne * gne; tse += gse * gse; tnese += gse * gne;
    }
    vec3 T = vec3(tne, tse, tnese) / 8.0;
    float tr = T.x + T.y;
    T = vec3(0.5 * tr + T.z, 0.5 * tr - T.z, 0.5 * (T.y - T.x));      // diagonal axes -> xx, yy, xy
    vec4 nz = noiseAt(meanL, 1);
    float varL = nz.y;                     // variance of a luma difference
    if (gd > 0.0) gd *= gd / (gd + nz.x);  // green disagreement over its noise rms
    float txx = T.x, tyy = T.y, txy = T.z;
    float trace = txx + tyy, delta = txx - tyy, gap = length(vec2(delta, 2.0 * txy));
    float l1 = max(0.0, 0.5 * (trace + gap)), l2 = max(0.0, 0.5 * (trace - gap));
    vec2 e1 = gap > 0.0 ? normalize(delta >= 0.0 ? vec2(gap + delta, 2.0 * txy) : vec2(2.0 * txy, gap - delta)) : vec2(1.0, 0.0);
    vec2 e2 = vec2(-e1.y, e1.x);
    float s1 = sqrt(l1), s2 = sqrt(l2);
    float coh = (s1 - s2) / (s1 + s2 + 1e-6);
    if (l1 > 0.0) l1 *= l1 / (l1 + varL);
    float strength = max(sqrt(l1), gd);
    float tBlur = clamp(1.0 - uP2.y * (strength - uP1.z), 0.0, 1.0);
    float tShrink = min(coh, 5.0 * strength);
    float a1 = mix(uP1.w, uP1.x, tShrink);
    float a2 = mix(uP1.w, uP1.y, coh);
    float k1 = mix(a1, uP2.x, tBlur);
    float k2 = mix(a2, uP2.x, coh);
    vec3 P = k1 * k1 * vec3(e1.x * e1.x, e1.y * e1.y, e1.x * e1.y) + k2 * k2 * vec3(e2.x * e2.x, e2.y * e2.y, e2.x * e2.y);
    o = vec4(P, 0.0);
}
