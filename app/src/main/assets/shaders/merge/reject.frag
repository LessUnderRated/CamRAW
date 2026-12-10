// Robustness of one moving frame per quad (their computeRejectionCoeff): colour distance between the reference's and
// the warped frame's local means, Wiener-shrunk by the noise, over the local std; harsher where the flow is not a plain
// shift and the area has detail; capped by the unblocker where the flow varies.
uniform sampler2D uRefStats;     // blurred
uniform sampler2D uMovStats;
uniform sampler2D uUnblock;      // per 8x8 raw pixels
uniform vec2 uUnblockScale;
uniform int uLayer;
uniform vec4 uRej;               // R_mult, R_threshold, M_th, k_std
uniform float uRBoost;
uniform float uUbMotion;
uniform float uSnrGate;          // HDR+: this frame is brighter than the reference (a long bracket frame)
out vec4 o;
void main() {
    ivec2 q = ivec2(gl_FragCoord.xy);
    vec2 g = gl_FragCoord.xy;                 // grey (quad) coordinates of this quad's centre
    vec2 uv = g / vec2(uQuadSize);
    vec4 fl = flowAt(g, uLayer);
    vec4 rs = texelFetch(uRefStats, q, 0);
    vec4 ms = warpStats(uMovStats, (g + fl.xy) / vec2(uQuadSize));
    float sd = min(rs.w, ms.w);
    vec3 cd = rs.xyz - ms.xyz; cd *= cd;
    vec4 nz = noiseAt(rs.x, 0);
    sd = max(sd, nz.w);
    cd *= cd / max(cd + 2.0 * nz.xyz, vec3(1e-30));
    float boost = (fl.z >= uRej.z && sd >= uRej.w * nz.w) ? uRBoost : 1.0;
    float r = (cd.x + cd.y + cd.z) / max(sd * sd, 1e-30);
    // a long bracket frame in the reference's deep shadow: the reference is noise there (signal under ~2x its noise),
    // so a difference says nothing - the comparison fades out instead of rejecting the cleaner frame now and then
    // (scattered colour specks in the shadows of the bracket test)
    if (uSnrGate > 0.5) r *= smoothstep(1.5, 4.0, max(max(rs.x, rs.y), rs.z) / max(nz.w, 1e-12));
    float wgt = exp2(min(-r * uRej.x * boost + uRej.y, 0.0));
    float ub = fl.z > uUbMotion ? texture(uUnblock, uv * uUnblockScale).r : 0.0;
    o = vec4(min(1.0 - ub, wgt));
}
