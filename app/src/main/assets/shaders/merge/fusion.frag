// Kernel-regression merge of the whole burst in one pass (their Alg. 4 + the reference fallback of Alg. 11): every
// output pixel gathers, from each frame, the 3x3 sensor samples around where the flow puts it, each weighted by an
// anisotropic Gaussian of its sub-pixel distance and the frame's robustness there, per colour. All three colours come
// from real samples (the merge demosaics). Where few frames were usable the reference's kernel widens (denoise).
// Output RGBA32F: linear R, G, B in 0..1 of the sensor range (reference brightness), and the frames used there.
uniform int uN;
uniform int uRef;
uniform float uGain[8];        // 0: frame missing (never arrived)
uniform float uClipSkip[8];     // 1: drop this frame's saturated samples (it is brighter than the reference)
uniform float uWeight[8];       // HDR+ bracket: how much more a frame counts (its exposure over the reference's: a long
                                // frame's shadows have that much less noise); unset / 0 = 1
uniform highp sampler2DArray uRobust;
uniform sampler2D uPrec;
uniform float uFrameT;
uniform float uFallbackBoost;
uniform int uY0;                // first output row of this strip
out vec4 o;
void main() {
    vec2 pix = vec2(gl_FragCoord.x, gl_FragCoord.y + float(uY0));
    vec2 uv = pix / vec2(uRawSize);
    vec2 g = pix * 0.5;
    vec3 P = texture(uPrec, uv).xyz;
    float acc = 0.0;
    for (int k = 0; k < uN; ++k) if (k != uRef && uGain[k] > 0.0) acc += texture(uRobust, vec3(uv, float(k))).r;
    vec3 num = vec3(0.0), den = vec3(0.0), numF = vec3(0.0), denF = vec3(0.0);
    for (int k = 0; k < uN; ++k) {
        bool isRef = k == uRef;
        if (uGain[k] <= 0.0) continue;
        float r = isRef ? 1.0 : texture(uRobust, vec3(uv, float(k))).r;
        if (r <= 1e-4) continue;
        vec2 fl = isRef ? vec2(0.0) : flowAt(g, k).xy * 2.0;
        vec3 Pk = (isRef && acc < uFrameT) ? P / uFallbackBoost : P;
        vec2 jm = pix - 0.5 + fl;
        ivec2 jc = ivec2(floor(jm + 0.5));
        for (int dy = -1; dy <= 1; ++dy) for (int dx = -1; dx <= 1; ++dx) {
            ivec2 j = jc + ivec2(dx, dy);
            if (any(lessThan(j, ivec2(0))) || any(greaterThanEqual(j, uRawSize))) continue;
            float v = rawAt(j, k);
            if (uClipSkip[k] > 0.5 && v >= 0.97) continue;
            v *= uGain[k];
            int q = (j.y & 1) * 2 + (j.x & 1);
            vec3 cm = vec3(equal(ivec3(uCh[q]), ivec3(0, 1, 2)));
            vec2 d = vec2(j) - jm;
            float e = max(0.0, d.x * d.x * Pk.x + 2.0 * d.x * d.y * Pk.z + d.y * d.y * Pk.y);
            float w = r * (uWeight[k] > 0.0 ? uWeight[k] : 1.0) * exp(-0.5 * e);
            num += cm * (w * v); den += cm * w;
            if (isRef) { float wf = exp(-0.5 * dot(d, d)); numF += cm * (wf * v); denF += cm * wf; }
        }
    }
    vec3 c = num / max(den, vec3(1e-30));
    vec3 cf = numF / max(denF, vec3(1e-30));
    o = vec4(mix(cf, c, step(vec3(1e-12), den)), 1.0 + acc);
}
