#version 300 es
// Lens ghosts, quarter resolution, per detected light source (FlareSources): each ghost is a defocused image of the
// aperture - a polygon of the lens' blades - at m * (source - centre) from the frame centre (paraxial ghost positions,
// Lee & Eisemann 2013), its own size (shrinking as 1/N when stopping down) and coating colour. A ghost's light is
// spread over its area, so big ghosts are faint and small ones bright (Zeiss, Blahnik & Voelker, "Reduction of
// reflections"); wide open a ghost's light crowds to its rim (caustic), stopped down it is an even polygon. Ring entries:
// a strongly defocused ghost seen as a thin ring / arc (HALO). Sources near the centre reflect more than at the edge.
precision highp float;
uniform vec2 uRes;
uniform float uAspect;       // width / height
uniform int uSrcN;
uniform vec4 uSrc[6];        // x, y (uv, row 0 = image top), radius (share of the long side), energy
uniform vec3 uSrcCol[6];
uniform int uGhostN;
uniform vec4 uGhost[10];     // m, size (share of the long side), weight, ring
uniform vec3 uGhostCol[10];
uniform float uGhosts;       // GHOSTS (x coating reflectance)
uniform float uHaloAmt;      // coating reflectance for the ring entries (HALO's own amount is the entry's weight)
uniform float uBlades;       // 0 = round
uniform float uRot;
uniform float uRound;        // effective blade roundness at this aperture
uniform float uOpen;         // 1 wide open .. 0 stopped down
out vec4 o;
const float PI = 3.14159265;

float polyR(vec2 u) {
    if (uBlades < 3.0) return 1.0;
    float seg = 2.0 * PI / uBlades;
    float k = mod(atan(u.y, u.x) - uRot, seg) - 0.5 * seg;
    return mix(cos(0.5 * seg) / cos(k), 1.0, uRound);
}

void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    vec3 acc = vec3(0.0);
    vec2 ar = vec2(uAspect, 1.0) / max(uAspect, 1.0);         // uv -> units of the long side
    for (int s = 0; s < 6; s++) {
        if (s >= uSrcN) break;
        vec2 off = uSrc[s].xy - 0.5;
        float E = uSrc[s].w;
        float central = 1.0 - 0.8 * clamp(length(off * ar) / 0.6, 0.0, 1.0);
        for (int g = 0; g < 10; g++) {
            if (g >= uGhostN) break;
            vec4 G = uGhost[g];
            vec2 d = (uv - (0.5 + G.x * off)) * ar;
            float R = G.y;
            float r = length(d);
            if (r > R * 1.3) continue;
            vec2 u = r > 1e-6 ? d / r : vec2(1.0, 0.0);
            float e = r / (R * polyR(u));
            float shape;
            if (G.w > 0.5) shape = exp(-(e - 1.0) * (e - 1.0) / 0.006);
            else shape = (1.0 - smoothstep(0.9, 1.0, e)) * (1.0 + 1.6 * uOpen * e * e * e * e);
            // energy over the ghost's area (R^2); dispersion: the edge a little red outside, blue inside
            vec3 disp = vec3(1.0 + 0.25 * smoothstep(0.85, 1.0, e), 1.0, 1.0 + 0.25 * (1.0 - smoothstep(0.6, 0.9, e)));
            // a disc spreads its light over its area (R^2), a thin ring around its circumference (R)
            float k = G.w > 0.5 ? uHaloAmt * 2e-4 / R : uGhosts * 5e-6 / (R * R);
            acc += k * E * central * G.z * shape * uGhostCol[g] * uSrcCol[s] * disp;
        }
    }
    o = vec4(acc, 1.0);
}
