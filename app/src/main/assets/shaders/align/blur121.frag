// BurstAlign.grey, second half: [1,2,1] / 4 on both axes (borders clamped), clipped to 0..1; then the brightness match
// to the reference (process(): x uGain, at most 1) when uApply.
uniform sampler2D uSrc;
uniform ivec2 uN;
uniform float uGain;
uniform int uApply;
out vec4 o;
void main() {
    ivec2 x = ivec2(gl_FragCoord.xy);
    float t[3];
    for (int j = -1; j <= 1; ++j) { int y = clamp(x.y + j, 0, uN.y - 1);
        t[j + 1] = 0.25 * texelFetch(uSrc, ivec2(max(0, x.x - 1), y), 0).r + 0.5 * texelFetch(uSrc, ivec2(x.x, y), 0).r + 0.25 * texelFetch(uSrc, ivec2(min(uN.x - 1, x.x + 1), y), 0).r; }
    float v = clamp(0.25 * t[0] + 0.5 * t[1] + 0.25 * t[2], 0.0, 1.0);
    if (uApply == 1) v = min(v * uGain, 1.0);
    o = vec4(v, 0.0, 0.0, 1.0);
}
