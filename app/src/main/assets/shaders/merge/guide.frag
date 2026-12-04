// Local statistics of one frame per quad (their computeGuide): 3x3-quad weighted mean colour of the square-rooted
// samples as YCoCg, and the local std (at least the two greens' disagreement). Output RGBA16F at quad resolution.
uniform int uLayer;
uniform float uGain;          // brightness of this frame relative to the reference
uniform float uKGreen;        // their k_green_diff_impact (2)
out vec4 o;
void main() {
    ivec2 q0 = ivec2(gl_FragCoord.xy);
    ivec2 qmax = uQuadSize - 1;
    vec3 avg = vec3(0.0), m0 = vec3(0.0), m1 = vec3(0.0);
    float gd = 0.0;
    for (int y = -1; y <= 1; ++y) for (int x = -1; x <= 1; ++x) {
        ivec2 q = clamp(q0 + ivec2(x, y), ivec2(0), qmax) * 2;
        vec4 s = sqrt(max(vec4(0.0), uGain * vec4(rawAt(q + uOffR, uLayer), rawAt(q + uOffG1, uLayer), rawAt(q + uOffG2, uLayer), rawAt(q + uOffB, uLayer))));
        vec3 rgb = vec3(s.x, s.y + s.z, s.w);
        m0 += rgb; m1 += rgb * rgb;
        float w = (x == 0 ? 0.5 : 0.25) * (y == 0 ? 0.5 : 0.25);
        avg += rgb * w;
        gd += abs(s.y - s.z) * w;
    }
    m0 /= 9.0; m1 /= 9.0;
    vec3 v3 = m1 - m0 * m0;
    float sd = max(sqrt(max(0.0, v3.x + v3.y + v3.z)) / 3.0, gd);
    vec3 ycc = vec3(0.25 * (avg.r + avg.g + avg.b), 0.25 * (avg.g - avg.r - avg.b), 0.5 * (avg.r - avg.b));
    vec3 greens = vec3(0.5 * ycc.y, 0.0, 0.0);
    o = vec4(mix(ycc, greens, min(1.0, uKGreen * gd)), sd);
}
