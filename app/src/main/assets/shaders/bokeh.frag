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
uniform sampler2D uArea;     // the disc's area share over the field (this file built with AREA_MAP): r in front of focus, g behind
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
uniform float uAstigPx;      // astigmatism: sagittal focus offset at the corner, px of CoC (tangential 3x)
uniform float uCatN;         // N / N0: stopping down shrinks the pupil inside the clipping apertures
uniform float uApodA;        // apodization: exp(-a r^4), a = 3.9 apod (N0/N)^2 (Canon DS / Sony STF profile)
uniform float uDiffRim;      // thin diffraction rim at the disc edge, both sides of focus, grows stopped down
uniform float uSaC0;         // px: blur size at which the spherical-aberration rim has halved
// Grain bookkeeping: alpha = share of the photo's grain variance this pixel still has after the gather (1 = all of it),
// so the final pass puts back exactly what was averaged away. uGrainA: correlation area of the grain in render px^2.
uniform float uGrainA;
out vec4 o;
// Crop rendering (effect infograph): this target is the part uFrame (x, y, w, h in frame uv) of the frame, whose full
// size at this pixel density is uFrameRes. Unset (0): the target is the whole frame.
uniform vec4 uFrame;
uniform vec2 uFrameRes;
vec4 frameRect() { return uFrame.z > 0.0 ? uFrame : vec4(0.0, 0.0, 1.0, 1.0); }
vec2 frameRes() { return uFrameRes.x > 0.0 ? uFrameRes : uRes; }
vec2 toFrame(vec2 uv) { vec4 F = frameRect(); return F.xy + uv * F.zw; }

const float PI = 3.14159265;

float hash(vec2 p) {
    p = fract(p * vec2(443.897, 441.423));
    p += dot(p, p.yx + 19.19);
    return fract((p.x + p.y) * p.x);
}

// Distance from the aperture centre to its boundary in direction u (unit), for field position q (1 = corner), for a
// sample whose signed CoC is c. Measured against LensTip / OpticalLimits bokeh crops and Zeiss CLN35 (Nasse 2010):
//  - blades: the pupil image is point-reflected on the other side of focus (odd blade counts show it)
//  - swirl: tangential discs, 1 - aspect ~ 0.42 q at full strength (Helios 44M-4 at f/2)
//  - astigmatism: tangential and sagittal foci off the focal plane, per-axis CoC c + k q^2 (k_T = 3 k_S, third-order
//    theory): radial and tangential blur differ by a constant, so the stretch flips between front and back of focus and
//    is strongest near focus
//  - cat's eye: the pupil clipped by two circles (front / rear apertures) of radius 1.06 offset by +-0.46 q along the
//    radius at full strength (fit to Sony 50/1.8, Sigma 50/1.2, Helios: corner area ~50%, aspect ~0.63; mid-field 72%,
//    0.76); stopping down shrinks the pupil inside them (uCatN = N / N0), so the shape clears in ~2 stops
// CAT'S EYE: two element rims clip the off-axis beam. Rims and their offsets are fixed in the lens, so in units of the
// pupil both grow as N / N0 and a cut of depth (Rc - off) clears at N / N0 = 1 / (Rc - off): two equal cuts left the eye
// in ~1 stop, while real lenses keep it to f/2.8-4 (Otus 55, GM 135 still 0.87 at f/2.8, XF23 / XF33 0.84-0.87 at f/2:
// OpticalLimits disc fields, cameralabs). That needs one rim cutting deeper than the other: offsets 1.7x and 0.3x
// (corner aspect 0.71 / 0.78 / 0.91 / round at f/1.4 / 2 / 2.8 / 4 for a cat-1 f/1.4 lens) - wide open the summed width
// is as before, stopped down the shallow cut clears first and the deep one lingers as a one-sided (lemon / D) cut.
// Signed distance (pupil units, < 0 inside) of the point p of the disc (offset from its centre / its radius) to the
// region both rims let through. A 2-D test, not a radius per direction: past cat ~1.36 the deep rim's circle no longer
// contains the disc's centre, and a radial shape collapsed the corner discs into spikes (Summilux 35 / Canon 50/0.95).
float catSd(vec2 p, vec2 q) {
    float ql = length(q);
    if (uCat <= 0.0 || ql < 1e-3) return -1.0;
    vec2 rd = q / ql;
    float catN = max(uCatN, 1.0); float Rc = 1.06 * catN;
    float off = uCat * 0.46 * ql * catN;
    return max(length(p + 1.7 * off * rd) - Rc,                    // rim at -rd: cuts the outer side
               length(p - 0.3 * off * rd) - Rc);                   // rim at +rd: the inner side
}
float shapeR(vec2 u, vec2 q, float c) {
    vec2 uu = c < 0.0 ? -u : u;
    float r = 1.0;
    if (uBlades >= 3.0) {
        float seg = 2.0 * PI / uBlades;
        float a = atan(uu.y, uu.x) - uRot;
        float k = mod(a, seg) - 0.5 * seg;
        r = mix(cos(0.5 * seg) / cos(k), 1.0, uRound);
    }
    float ql = length(q);
    if (ql > 1e-3) {
        vec2 rd = q / ql;
        float ur = dot(u, rd);
        float ut = u.x * -rd.y + u.y * rd.x;
        float sr = max(1.0 - uSwirl * 0.42 * ql, 0.25);
        float ac = max(abs(c), 0.5);
        float aT = clamp(abs(c + 3.0 * uAstigPx * ql * ql) / ac, 0.2, 3.0);
        float aS = clamp(abs(c + uAstigPx * ql * ql) / ac, 0.2, 3.0);
        float er = sr * (uAstigPx > 0.0 ? aT : 1.0), et = uAstigPx > 0.0 ? aS : 1.0;
        r *= inversesqrt((ur * ur) / (er * er) + (ut * ut) / (et * et));
    }
    if (uSqueeze > 1.001) r *= inversesqrt(u.x * u.x * uSqueeze * uSqueeze + u.y * u.y);   // oval (taller than wide)
    return max(r, 0.05);
}

// AREA of the disc shape (pupil polygon / swirl / astigmatism / squeeze, cut by the cat's-eye rims) as a share of the
// circle, at field position q0 (taps lie within the blur radius of it): a disc's light is spread over its real area, so a
// clipped, bladed or squeezed disc isn't under-weighted (foreground coverage read low: 0.5 for a 2x squeeze or a deep
// cat's eye). A 10 x 10 grid over the unit square.
float areaShare(vec2 q0, float c) {
    float inA = 0.0;
    for (int gy = 0; gy < 10; gy++) for (int gx = 0; gx < 10; gx++) {
        vec2 p = (vec2(float(gx), float(gy)) + 0.5) / 5.0 - 1.0;
        float pl = length(p);
        vec2 pu = pl > 1e-4 ? p / pl : vec2(1.0, 0.0);
        if (pl <= shapeR(pu, q0, c) && catSd(p, q0) <= 0.0) inA += 1.0;
    }
    return max(inA / (100.0 * PI / 4.0), 0.05);
}

#ifdef AREA_MAP
// without astigmatism the share depends only on where in the field a pixel is and on its side of focus: drawn once into a
// small map, where the gather used to work it out again for every pixel (as much arithmetic as 60 of its taps)
void main() {
    vec2 FR = frameRes();
    vec2 q0 = (toFrame(gl_FragCoord.xy / uRes) * 2.0 - 1.0) * vec2(FR.x / FR.y, 1.0) / length(vec2(FR.x / FR.y, 1.0));
    o = vec4(areaShare(q0, -1.0), areaShare(q0, 1.0), 0.0, 1.0);
}
#else
void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    vec4 cen = texelFetch(uSrc, ivec2(gl_FragCoord.xy), 0);
    float cp = cen.a;
    float R = texture(uTileMax, uv).r;
    if (R < 0.6 && uDisp < 0.3) { o = vec4(cen.rgb, 1.0); return; }
    float gA = max(uGrainA, 1.0);
    float bgK = 0.0, fgK = 0.0;      // sum of w^2 * (variance kept by the mip level read), green channel
    R = max(R + abs(uDisp), 1.0);

    vec2 FR = frameRes();
    vec2 fieldScale = vec2(FR.x / FR.y, 1.0) / length(vec2(FR.x / FR.y, 1.0));
    vec3 bgC = vec3(0.0), bgW = vec3(0.0), fgC = vec3(0.0), fgW = vec3(0.0), fgA = vec3(0.0);
    float fgR = 0.0;                 // weighted mean blur radius of the foreground samples (grain bookkeeping)
    float rot = hash(gl_FragCoord.xy + uSeed) * 2.0 * PI;
    float tapArea = PI * R * R / float(uTaps);
    // Each tap stands for ~tapArea pixels: read colour pre-averaged over that footprint so small
    // bright sources (street lights) are never missed -> clean, energy-correct bokeh balls.
    float lod = clamp(log2(sqrt(tapArea)) - 0.5, 0.0, 5.0);
    float r1 = R * sqrt(1.0 / float(uTaps));             // outer radius of spiral tap 1's share
    ivec2 lim = ivec2(uRes) - 1;
    vec3 kc = vec3(-0.5, 1.0, -0.5) * uDisp;

    // the share of the circle the disc shape covers here. With astigmatism it depends on the blur itself: worked out per pixel
    float areaF = uAstigPx > 0.0 ? areaShare((toFrame(uv) * 2.0 - 1.0) * fieldScale, cp)
                                 : (cp < 0.0 ? texture(uArea, uv).r : texture(uArea, uv).g);
    // no disc reaches farther than this many of its own radii (astigmatism stretches it, everything else cuts into it)
    float reach = uAstigPx > 0.0 ? 3.0 : 1.0;
    // the spiral's direction, turned by the golden angle from tap to tap (a sine and a cosine per tap otherwise)
    vec2 dir = vec2(cos(rot), sin(rot));
    const mat2 turn = mat2(-0.73736888, 0.67549029, -0.67549029, -0.73736888);

    for (int i = 0; i <= uTaps; i++) {
        vec2 off = vec2(0.0);
        if (i > 0) {
            float rr = sqrt((float(i) - 0.5) / float(uTaps)) * R;
            dir = turn * dir;
            off = rr * dir;
        }
        vec2 suv = uv + off / uRes;
        float c = texelFetch(uSrc, clamp(ivec2(suv * uRes), ivec2(0), lim), 0).a;
        float d = length(off);
        // most taps land on something whose own disc stops short of this pixel, or is hidden behind it: nothing to add,
        // so neither its shape nor its colour is worked out
        if (d > max(abs(c) + abs(uDisp), 0.5) * reach + 0.5) continue;
        float vis = c > cp + 1.0 ? clamp(abs(cp) - d + 1.0, 0.0, 1.0) : 1.0;
        if (vis <= 0.0) continue;
        vec2 u = d > 1e-4 ? -off / d : vec2(1.0, 0.0);
        vec2 q = (toFrame(suv) * 2.0 - 1.0) * fieldScale;
        float sr = shapeR(u, q, c);

        vec3 rc = max(abs(vec3(c) + kc), vec3(0.5));
        vec3 edge = rc * sr;
        // the cat's-eye clip in pixels: signed distance of this pixel from the region the rims pass
        vec2 pv = u * d;                                                   // source -> this pixel, px
        vec3 sdC = vec3(catSd(pv / rc.r, q) * rc.r, catSd(pv / rc.g, q) * rc.g, catSd(pv / rc.b, q) * rc.b);
        vec3 cov = clamp(edge - d + 0.5, 0.0, 1.0) * clamp(0.5 - sdC, 0.0, 1.0);
        if (max(cov.r, max(cov.g, cov.b)) <= 0.0) continue;
        // Pre-filter only as much as this sample's OWN blur allows: sharp samples (and the centre pixel)
        // read full detail; strongly defocused ones read the footprint-averaged colour.
        // (the centre tap too: a defocused light read at full detail at its own spot left a bright speck in its disc)
        float tl = clamp(log2(max(min(sqrt(tapArea), abs(c) * 0.7), 1.0)) - 0.5, 0.0, lod);
        vec4 s = vec4(textureLod(uSrc, suv, tl).rgb, c);
        float kl = gA / (gA + exp2(2.0 * tl) - 1.0);        // a mip texel averages 4^tl pixels
        float big = smoothstep(2.0, 6.0, abs(c));
        vec3 prof = vec3(1.0);
        if (big > 0.0) {                                                   // a disc of a couple of pixels has no structure
            vec3 rn = clamp(d / edge, 0.0, 1.0);
            // Spherical aberration (CLN35 p.36-39): on one side of focus a thin bright ring at the rim (flat inside), on the
            // other a disc fading to its edge; both weaker the larger the blur. + = rim behind focus (over-corrected).
            float sa = uRim * sign(c) * big / (1.0 + abs(c) / max(uSaC0, 1.0));
            // the caustic ring widens with the aberration: thin for a slight rim, a broad bright band on soap-bubble lenses
            // (Trioplan: rim ~2.2x the inside over ~10-15% of the radius, 35mmc / phillipreeve samples)
            float rimW = 0.0064 * (1.0 + 4.0 * max(abs(uRim) - 0.5, 0.0));
            vec3 ring = exp(-(1.0 - rn) * (1.0 - rn) / rimW);
            prof = sa > 0.0 ? 1.0 + 2.4 * sa * ring : max(vec3(0.05), 1.0 + 0.85 * sa * rn * rn);
            prof *= 1.0 + uDiffRim * big * exp(-(1.0 - rn) * (1.0 - rn) / 0.0025);   // diffraction rim, stopped down
            // the cut edge of a cat's-eye disc is outlined (it is the barrel's rim, focused differently from the stop): a
            // bright edge on the clipped side only - Nokton 40, Summilux 35, Canon 50/0.95 (phillipreeve), XF corner lemons
            // (OpticalLimits disc fields)
            vec3 cutW = sdC / max(rc, vec3(1.0));                               // distance to the cut, share of the radius
            prof *= 1.0 + 0.9 * big * exp(-cutW * cutW / 0.004) * step(cutW, vec3(0.0));
            // onion rings: diamond-turning marks on aspherical moulds - concentric, slightly uneven rings. ~6 per radius: a tap
            // reads its light pre-averaged over ~0.06 R, which erased finer rings (9.5 per radius measured +-0.9%). Amplitude
            // set so the rendered disc measures ~2.7% rms / 10% p-p at full strength, as real onion-ring discs do
            prof *= 1.0 + uOnion * 0.10 * big * sin(rn * 40.0 + 1.7 * sin(rn * 15.0));
            prof *= exp(-uApodA * big * rn * rn * rn * rn);                      // apodization (radial ND)
        }
        vec3 area = PI * rc * rc * areaF;
        // each spiral tap stands for tapArea pixels, the centre tap for the pixel itself: weighted alike it counted a
        // defocused light twice near its own position (a bright speck in the middle of every disc)
        // ...but spiral tap 1 stands for the whole disc of radius R sqrt(1/N) round this pixel, the pixel included: once the
        // pixel's own blur covers that disc the centre tap counts the pixel twice (+25% speck in every f/4 disc, measured)
        float w0 = 1.0 - smoothstep(r1, r1 + 1.0, abs(c));
        vec3 w = cov * prof / area * (i == 0 ? w0 : tapArea);

        if (c < cp - 1.0) {
            fgC += s.rgb * w;
            fgW += w;
            fgK += w.g * w.g * kl;
            fgR += w.g * abs(c);
            fgA += w;
        } else {
            bgC += s.rgb * w * vis;
            bgW += w * vis;
            bgK += w.g * w.g * vis * vis * kl;
        }
    }
    vec3 bg = mix(cen.rgb, bgC / max(bgW, vec3(1e-8)), step(vec3(1e-8), bgW));
    // a blur under about a pixel is no blur: fade in from the untouched pixel, so pixels just over the tile threshold
    // don't soften visibly next to ones that skipped the gather (seams along tile edges)
    float fade = smoothstep(0.5, 1.5, abs(cp) + abs(uDisp));
    bg = mix(cen.rgb, bg, fade);
    vec3 fg = fgC / max(fgW, vec3(1e-8));
    vec3 a = clamp(fgA, 0.0, 1.0);
    // GRAIN LEFT (variance share) - what the final pass tops up to the photo's grain:
    // variance of a weighted mean of independent samples, sum w^2 k / (sum w)^2 ... but the taps are not independent
    // when the disc is small: 160 taps inside a 1 px disc read the same ~3 pixels (bilinear), and that sum said 2% of the
    // grain was left where ~25% was. A disc of radius r averages ~pi r^2 pixels, ~pi r^2 / gA independent grain
    // spots, so at least gA / (gA + pi r^2 area) is left - the same form as a mip texel's kl above.
    float kb = bgW.g > 1e-8 ? bgK / (bgW.g * bgW.g) : 1.0;
    float kf = fgW.g > 1e-8 ? fgK / (fgW.g * fgW.g) : 1.0;
    float rb = max(abs(cp), 0.5), rf = fgW.g > 1e-8 ? max(fgR / fgW.g, 0.5) : 1.0;
    kb = max(kb, gA / (gA + PI * rb * rb * areaF));
    kf = max(kf, gA / (gA + PI * rf * rf * areaF));
    // ...and the fade from the untouched pixel: its own grain at (1 - fade)^2, the gather's at fade^2, and their
    // covariance (the pixel's share of the gather, ~kb) twice - measured grain was 1.37x the photo's at blur 0.3-1 px
    kb = (1.0 - fade) * (1.0 - fade) + fade * fade * kb + 2.0 * fade * (1.0 - fade) * kb;
    float keep = clamp((1.0 - a.g) * (1.0 - a.g) * kb + a.g * a.g * kf, 0.0, 1.0);
    o = vec4(mix(bg, fg, a), keep);
}
#endif
