#version 300 es
// Pass 3: physically-motivated scatter-as-gather defocus.
//  * every neighbour is a disc (aperture polygon, cat's-eye clipped, swirl-stretched) of its own CoC
//  * per-channel CoC => longitudinal chromatic aberration (magenta front / green back fringes)
//  * spherical-aberration intensity profile: bright rim on one side of focus, soft on the other
//  * foreground discs are composited over the background with an estimated coverage alpha,
//    background discs are only visible within the centre pixel's own blur (no halo over sharp edges)
precision highp float;
uniform sampler2D uSrc;      // rgb linear, a = signed CoC px  (mipmapped: colour is read at the tap's footprint)
uniform sampler2D uTileMax;  // dilated max |CoC|
uniform vec2 uRes;
uniform int uTaps;
uniform float uSeed;
uniform float uBlades;       // 0 = circular, else number of blades
uniform float uRot;          // blade rotation (rad)
uniform float uRound;        // 0 straight blades .. 1 round
uniform float uCat;          // cat's eye (mechanical vignetting) 0..1
uniform float uSwirl;        // 0..1 tangential stretch toward the edge
uniform float uRim;          // -1..1 spherical aberration (+ = bright rim behind focus)
uniform float uDisp;         // longitudinal CA, px of CoC
uniform float uOnion;        // 0..1 onion-ring texture inside bokeh (aspherical elements)
uniform float uApod;         // 0..1 apodization (soft, feathered disc edge)
uniform float uSqueeze;      // anamorphic squeeze (1 = spherical, 1.33/2.0 = oval discs)
uniform float uAstig;        // 0..1 off-axis astigmatism (tangential stretch toward the edge)
// Grain bookkeeping: alpha = share of the photo's grain variance this pixel still has after the gather (1 = all of it),
// so the final pass puts back exactly what was averaged away. uGrainA: correlation area of the grain in render px^2.
uniform float uGrainA;
out vec4 o;

const float GA = 2.39996323;
const float PI = 3.14159265;

float hash(vec2 p) {
    p = fract(p * vec2(443.897, 441.423));
    p += dot(p, p.yx + 19.19);
    return fract((p.x + p.y) * p.x);
}

// Distance from the aperture centre to its boundary in direction u (unit), for field position q.
float shapeR(vec2 u, vec2 q) {
    float r = 1.0;
    if (uBlades >= 3.0) {
        float seg = 2.0 * PI / uBlades;
        float a = atan(u.y, u.x) - uRot;
        float k = mod(a, seg) - 0.5 * seg;
        r = mix(cos(0.5 * seg) / cos(k), 1.0, uRound);
    }
    float ql = length(q);
    if (ql > 1e-3) {
        vec2 rd = q / ql;
        float ur = dot(u, rd);
        float ut = u.x * -rd.y + u.y * rd.x;
        float sr = max(1.0 - uSwirl * 0.8 * pow(ql, 1.5) - uAstig * 0.45 * ql * ql, 0.2);   // swirl / astigmatism
        r *= inversesqrt((ur * ur) / (sr * sr) + ut * ut);
        vec2 c = rd * (uCat * 1.25 * pow(ql, 1.6));          // second (rear) pupil offset
        float uc = dot(u, c);
        float disc = uc * uc - dot(c, c) + 1.0;
        r = min(r, uc + sqrt(max(disc, 0.0)));
    }
    if (uSqueeze > 1.001) r *= inversesqrt(u.x * u.x * uSqueeze * uSqueeze + u.y * u.y);   // oval (taller than wide)
    return max(r, 0.05);
}

void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    vec4 cen = texelFetch(uSrc, ivec2(gl_FragCoord.xy), 0);
    float cp = cen.a;
    float R = texture(uTileMax, uv).r;
    if (R < 0.6 && uDisp < 0.3) { o = vec4(cen.rgb, 1.0); return; }
    float gA = max(uGrainA, 1.0);
    float bgK = 0.0, fgK = 0.0;      // sum of w^2 * (variance kept by the mip level read), green channel
    R = max(R + abs(uDisp), 1.0);

    vec2 fieldScale = vec2(uRes.x / uRes.y, 1.0) / length(vec2(uRes.x / uRes.y, 1.0));
    vec3 bgC = vec3(0.0), bgW = vec3(0.0), fgC = vec3(0.0), fgW = vec3(0.0), fgA = vec3(0.0);
    float rot = hash(gl_FragCoord.xy + uSeed) * 2.0 * PI;
    float tapArea = PI * R * R / float(uTaps);
    // Each tap stands for ~tapArea pixels: read colour pre-averaged over that footprint so small
    // bright sources (street lights) are never missed -> clean, energy-correct bokeh balls.
    float lod = clamp(log2(sqrt(tapArea)) - 0.5, 0.0, 5.0);
    ivec2 lim = ivec2(uRes) - 1;
    vec3 kc = vec3(-0.5, 1.0, -0.5) * uDisp;

    for (int i = 0; i <= uTaps; i++) {
        vec2 off = vec2(0.0);
        if (i > 0) {
            float rr = sqrt((float(i) - 0.5) / float(uTaps)) * R;
            float th = float(i) * GA + rot;
            off = rr * vec2(cos(th), sin(th));
        }
        vec2 suv = uv + off / uRes;
        float c = texelFetch(uSrc, clamp(ivec2(suv * uRes), ivec2(0), lim), 0).a;
        // Pre-filter only as much as this sample's OWN blur allows: sharp samples (and the centre pixel)
        // read full detail; strongly defocused ones read the footprint-averaged colour.
        float tl = i == 0 ? 0.0 : clamp(log2(max(min(sqrt(tapArea), abs(c) * 0.7), 1.0)) - 0.5, 0.0, lod);
        vec4 s = vec4(textureLod(uSrc, suv, tl).rgb, c);
        float kl = gA / (gA + exp2(2.0 * tl) - 1.0);        // a mip texel averages 4^tl pixels
        float d = length(off);
        vec2 u = d > 1e-4 ? -off / d : vec2(1.0, 0.0);
        vec2 q = (suv * 2.0 - 1.0) * fieldScale;
        float sr = shapeR(u, q);

        vec3 rc = max(abs(vec3(c) + kc), vec3(0.5));
        vec3 edge = rc * sr;
        vec3 cov = clamp(edge - d + 0.5, 0.0, 1.0);
        vec3 rn = clamp(d / edge, 0.0, 1.0);
        float sa = uRim * sign(c) * smoothstep(1.0, 5.0, abs(c));
        vec3 prof = max(vec3(0.0), 1.0 + sa * (2.0 * rn * rn - 1.0));
        float big = smoothstep(2.0, 6.0, abs(c));
        prof *= 1.0 + uOnion * 0.6 * big * sin(rn * rn * 18.0);             // onion rings
        prof *= mix(vec3(1.0), exp(-3.0 * rn * rn), uApod * big);            // apodization
        vec3 area = PI * rc * rc;
        vec3 w = cov * prof / area;

        if (c < cp - 1.0) {
            fgC += s.rgb * w;
            fgW += w;
            fgK += w.g * w.g * kl;
            fgA += w * tapArea;
        } else {
            float vis = (c > cp + 1.0) ? clamp(abs(cp) - d + 1.0, 0.0, 1.0) : 1.0;
            bgC += s.rgb * w * vis;
            bgW += w * vis;
            bgK += w.g * w.g * vis * vis * kl;
        }
    }
    vec3 bg = mix(cen.rgb, bgC / max(bgW, vec3(1e-8)), step(vec3(1e-8), bgW));
    vec3 fg = fgC / max(fgW, vec3(1e-8));
    vec3 a = clamp(fgA, 0.0, 1.0);
    // variance of a weighted mean of independent samples: sum w^2 k / (sum w)^2; background and foreground mix by a
    float kb = bgW.g > 1e-8 ? bgK / (bgW.g * bgW.g) : 1.0;
    float kf = fgW.g > 1e-8 ? fgK / (fgW.g * fgW.g) : 1.0;
    float keep = clamp((1.0 - a.g) * (1.0 - a.g) * kb + a.g * a.g * kf, 0.0, 1.0);
    o = vec4(mix(bg, fg, a), keep);
}
