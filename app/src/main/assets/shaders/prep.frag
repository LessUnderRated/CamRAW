#version 300 es
// Pass 1: linearize the photo, upsample Depth Pro 2 inverse depth with a joint-bilateral filter
// guided by the photo, and compute each pixel's signed circle-of-confusion radius (px).
// Output: rgb = scene-linear colour (highlights re-expanded), a = signed CoC (- front, + behind).
precision highp float;
uniform sampler2D uImage;   // sRGB photo, upright
uniform sampler2D uDepth;   // inverse depth (D = uDK / texel), low res, upright
uniform sampler2D uDepth2;  // second depth map for temporal interpolation (live preview)
uniform float uDepthMix;    // 0 = uDepth, 1 = uDepth2
uniform sampler2D uGuide;   // photo resized to depth resolution (sRGB)
uniform vec2 uRes;
uniform vec2 uDepthRes;
uniform float uDK;          // metric depth D = uDK / depthTexel   (meters)
uniform float uFocusD;      // focus distance S (meters)
uniform float uCocK;        // CoC radius in px = uCocK * (1 - S/D)
uniform float uMaxCoc;
uniform float uHighlights;  // 0..1  how much clipped highlights are re-expanded (bokeh balls)
uniform float uExposure;    // stops
uniform float uMatchInv[9]; // RAW develop: inverse of its colour-match matrix (row-major)
uniform float uMatchAmt;    // 1 - COLOR MATCH: 0 keeps the develop's colour, 1 = back to before the match (where it mattered)
// PHONE LOOK: the phone JPEG's large-scale colour/brightness minus the develop (sRGB-encoded), low-res, and the develop
// at that resolution as the guide for a joint-bilateral upsample (no bleeding across edges).
uniform sampler2D uPhoneDiff;
uniform sampler2D uPhoneGuide;
uniform vec2 uPhoneRes;
uniform float uPhoneAmt;    // 0 = develop .. 1 = phone look
uniform float uPhoneCrop;   // the image is the centre 1/crop of the develop the map was made for
uniform float uEdge;        // joint-bilateral range weight (EDGE SNAP), default 80
uniform float uSpatial;     // joint-bilateral spatial weight (1/SMOOTH^2), default 0.7
uniform float uFarClip;
uniform float uStride;     // SMOOTH: kernel footprint in depth texels (support grows with SMOOTH)     // meters; distances beyond are clipped (sky)
uniform float uRange;       // FOCUS RANGE: half-width of the sharp zone, as a fraction of 1/S
uniform float uFieldSoft;   // px of blur at the frame corner for in-focus subjects (coma/field curvature)
uniform float uDiffPx;      // diffraction blur radius px (Airy, grows with f-number)
out vec4 o;

vec3 phoneDelta(vec2 uv, vec3 c) {
    vec2 q = (0.5 + (uv - 0.5) / uPhoneCrop) * uPhoneRes - 0.5;
    vec2 b = floor(q);
    vec3 acc = vec3(0.0); float ws = 0.0;
    for (int j = -1; j <= 2; j++) for (int i = -1; i <= 2; i++) {
        vec2 cell = b + vec2(float(i), float(j));
        vec2 tuv = (clamp(cell, vec2(0.0), uPhoneRes - 1.0) + 0.5) / uPhoneRes;
        vec2 dd = cell - q;
        vec3 dc = texture(uPhoneGuide, tuv).rgb - c;
        float w = exp(-dot(dd, dd) * 0.7) * (exp(-dot(dc, dc) * 40.0) + 1e-3);
        acc += w * texture(uPhoneDiff, tuv).rgb; ws += w;
    }
    return acc / ws;
}
vec3 toEnc(vec3 l) { l = max(l, vec3(0.0)); return mix(l * 12.92, 1.055 * pow(l, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, l)); }
vec3 toLin(vec3 c) { return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(0.04045, c)); }

void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    vec3 c = texture(uImage, uv).rgb;

    vec2 dp = uv * uDepthRes - 0.5;
    vec2 base = floor(dp);
    float wsum = 0.0, isum = 0.0;
    for (int j = -1; j <= 2; j++) {
        for (int i = -1; i <= 2; i++) {
            vec2 cell = base + (vec2(float(i), float(j)) - 0.5) * uStride + 0.5;
            vec2 tuv = (cell + 0.5) / uDepthRes;
            float inv = mix(texture(uDepth, tuv).r, texture(uDepth2, tuv).r, uDepthMix);
            vec3 g = texture(uGuide, tuv).rgb;
            vec2 dd = cell - dp;
            vec3 dc = g - c;
            float w = exp(-dot(dd, dd) * uSpatial) * exp(-dot(dc, dc) * uEdge) + 1e-6;
            wsum += w;
            isum += w * inv;
        }
    }
    float inv = max(isum / wsum, 1e-6);
    float D = min(uDK / inv, uFarClip);
    // CoC = K (1 - S/D) = K S (1/S - 1/D); a focus range keeps |1/S - 1/D| <= band perfectly sharp.
    float dInv = 1.0 / uFocusD - 1.0 / D;
    float band = uRange / uFocusD;
    float dEff = sign(dInv) * max(abs(dInv) - band, 0.0);
    float coc = clamp(uCocK * uFocusD * dEff, -uMaxCoc, uMaxCoc);
    // Off-axis aberrations and diffraction add a blur floor in quadrature (even for in-focus subjects).
    vec2 fq = (uv * 2.0 - 1.0) * vec2(uRes.x / uRes.y, 1.0) / length(vec2(uRes.x / uRes.y, 1.0));
    float floorPx = length(vec2(uFieldSoft * dot(fq, fq), uDiffPx));
    if (floorPx > 0.01) coc = (coc < 0.0 ? -1.0 : 1.0) * sqrt(coc * coc + floorPx * floorPx);

    // PHONE LOOK: add the phone's large-scale difference (detail stays the RAW's); tiny differences are left alone
    if (uPhoneAmt > 0.0) {
        vec3 d = phoneDelta(uv, c);
        d *= smoothstep(0.02, 0.06, max(abs(d.r), max(abs(d.g), abs(d.b))));
        c = clamp(c + uPhoneAmt * d, 0.0, 1.0);
    }
    vec3 lin = toLin(c) * exp2(uExposure);
    // COLOR MATCH: back toward the develop before the per-shot colour match (its inverse matrix), only where the match
    // changed the colour notably (strong reds, blues...); neutrals, skin and small shifts stay matched.
    if (uMatchAmt != 0.0) {
        vec3 u = max(vec3(uMatchInv[0] * lin.r + uMatchInv[1] * lin.g + uMatchInv[2] * lin.b,
                          uMatchInv[3] * lin.r + uMatchInv[4] * lin.g + uMatchInv[5] * lin.b,
                          uMatchInv[6] * lin.r + uMatchInv[7] * lin.g + uMatchInv[8] * lin.b), vec3(0.0));
        vec3 dE = abs(toEnc(min(u, vec3(1.0))) - toEnc(min(lin, vec3(1.0))));
        float notable = smoothstep(0.10, 0.25, max(dE.r, max(dE.g, dE.b)));
        lin = max(lin + uMatchAmt * notable * (u - lin), vec3(0.0));
    }
    // "Clipped" uses the mean of the top two channels: a blown light (white or warm) has both high, while a saturated
    // colour (sunlit red fabric: R at 1, G/B low) has one - boosting that and clipping per channel turned red to white.
    float m = 0.5 * (max(max(c.r, c.g), c.b) + max(min(c.r, c.g), min(max(c.r, c.g), c.b)));
    // Re-expand clipped highlights ONLY where they will be defocused (bokeh energy). In-focus
    // glints keep their original value, so sharp areas never glow or sparkle.
    float defocus = smoothstep(1.5, 8.0, abs(coc));
    // Only real lights (a near-clipped spot clearly brighter than its surround), not whole blown walls/windows:
    // the old gate boosted every clipped area, which washed out bright scenes.
    float boost = uHighlights * defocus * pow(smoothstep(0.88, 1.0, m), 3.0);
    if (boost > 0.0) {
        // A light is small: brighter than (nearly) every probe on two rings around it (10 and 24 px at the 1440 px preview,
        // scaled so export matches). An average let the borders of big blown areas (sunlit fabric, walls) pass,
        // which boosted a band along every edge and melted whole surfaces into white.
        vec2 rr = 10.0 * max(uRes.x, uRes.y) / 1440.0 / uRes;
        // 3rd-brightest of 16 probes: up to two neighbouring lights (string lights) are allowed, while any edge or
        // corner of a large bright area covers 4+ probes.
        vec3 top = vec3(0.0);
        for (int i = 0; i < 16; i++) {
            float a = float(i / 2) * 0.785398 + 0.39;
            vec2 d = vec2(cos(a), sin(a)) * rr * (i % 2 == 0 ? 1.0 : 2.4);
            float v = dot(texture(uImage, uv + d).rgb, vec3(0.2126, 0.7152, 0.0722));
            top = v > top.x ? vec3(v, top.xy) : v > top.y ? vec3(top.x, v, top.y) : vec3(top.xy, max(top.z, v));
        }
        float ring = top.z;
        float isolated = smoothstep(0.06, 0.22, dot(c, vec3(0.2126, 0.7152, 0.0722)) - ring);
        lin *= 1.0 + 12.0 * boost * isolated;
    }
    o = vec4(lin, coc);
}
