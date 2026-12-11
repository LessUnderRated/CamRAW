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
uniform float uStepM;       // EQUIV mapping: the photographer steps back to m x the distance to keep the framing (1 otherwise)
uniform float uMinFocus;    // the lens' closest focus (m): nearer than that the subject itself is out of focus
uniform float uCocK;        // CoC radius in px = uCocK * (1 - S/D)
uniform float uMaxCoc;
uniform float uHighlights;  // 0..1  how much clipped highlights are re-expanded (bokeh balls)
uniform float uExposure;    // stops
// TAP (TapTone): local exposure - the tapped spot's base brightness gets uTap.x EV, fading to none at base uTap.z, so
// lifting a dark spot leaves the highlights (or darkening a bright one leaves the shadows) as they were. The base is the
// guided filter of log2 luma (He et al., fast version: coefficients at 1/4 size, applied here at full size):
// B = a * log2(luma) + b - smooth inside areas, following edges. uTap: x gain EV, y spot base, z far base, w on.
uniform sampler2D uTapAB;
uniform vec4 uTap;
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
// Crop rendering (effect infograph): this target is the part uFrame (x, y, w, h in frame uv) of the frame, whose full
// size at this pixel density is uFrameRes. Unset (0): the target is the whole frame.
uniform vec4 uFrame;
uniform vec2 uFrameRes;
vec4 frameRect() { return uFrame.z > 0.0 ? uFrame : vec4(0.0, 0.0, 1.0, 1.0); }
vec2 frameRes() { return uFrameRes.x > 0.0 ? uFrameRes : uRes; }
vec2 toFrame(vec2 uv) { vec4 F = frameRect(); return F.xy + uv * F.zw; }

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
    vec2 fu = toFrame(uv);              // position in the whole frame (depth, field, phone look)

    vec2 dp = fu * uDepthRes - 0.5;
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
    // Distances as the simulated lens sees them. EQUIV keeps the phone's framing with a longer lens by stepping back:
    // everything moves (m - 1) S further away, D' = D + (m - 1) S, focus at S' = m S (scaling the whole scene by m
    // instead over-blurred near things: 5x at D = S/2 for m = 3). A focus closer than the lens can reach sits at its
    // closest focus, so the subject itself softens (it used to stay sharp with a weaker blur).
    float mS = max(uStepM, 1.0);
    float Dp = D + (mS - 1.0) * uFocusD;
    float Sp = max(mS * uFocusD, uMinFocus);
    float dInv = 1.0 / Sp - 1.0 / Dp;
    float band = uRange / Sp;
    float dEff = sign(dInv) * max(abs(dInv) - band, 0.0);
    float coc = clamp(uCocK * Sp * dEff, -uMaxCoc, uMaxCoc);      // K (1 - S'/D'), K at S' (LensMath)
    // Off-axis aberrations and diffraction add a blur floor in quadrature (even for in-focus subjects).
    vec2 FR = frameRes();
    vec2 fq = (fu * 2.0 - 1.0) * vec2(FR.x / FR.y, 1.0) / length(vec2(FR.x / FR.y, 1.0));
    float floorPx = length(vec2(uFieldSoft * dot(fq, fq), uDiffPx));
    if (floorPx > 0.01) coc = (coc < 0.0 ? -1.0 : 1.0) * sqrt(coc * coc + floorPx * floorPx);

    // PHONE LOOK: add the phone's large-scale difference (detail stays the RAW's); tiny differences are left alone
    if (uPhoneAmt > 0.0) {
        vec3 d = phoneDelta(fu, c);
        d *= smoothstep(0.02, 0.06, max(abs(d.r), max(abs(d.g), abs(d.b))));
        c = clamp(c + uPhoneAmt * d, 0.0, 1.0);
    }
    vec3 lin = toLin(c) * exp2(uExposure);
    if (uTap.w > 0.5) {
        vec2 ab = texture(uTapAB, fu).rg;
        float B = ab.x * log2(max(dot(toLin(c), vec3(0.2126, 0.7152, 0.0722)), 1e-5)) + ab.y;
        lin *= exp2(uTap.x * (1.0 - clamp((B - uTap.y) / (uTap.z - uTap.y), 0.0, 1.0)));
    }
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
    // Brightest channel: warm and coloured lights (tungsten, sodium, LED) clip in one or two channels. Large saturated
    // surfaces (sunlit red fabric) are excluded by the isolation test below, not by colour.
    float m = max(max(c.r, c.g), c.b);
    // Re-expand clipped highlights ONLY where they will be defocused (bokeh energy). In-focus
    // glints keep their original value, so sharp areas never glow or sparkle.
    // in frame-relative terms (1.5..8 px on the 1440 px preview): in pixels, the 4000 px export boosted lights the
    // preview showed unboosted (up to ~10x brighter around mildly blurred lights in the saved photo)
    float pxk = max(FR.x, FR.y) / 1440.0;
    float defocus = smoothstep(1.5 * pxk, 8.0 * pxk, abs(coc));
    // Only real lights (a near-clipped spot clearly brighter than its surround), not whole blown walls/windows:
    // the old gate boosted every clipped area, which washed out bright scenes.
    float boost = uHighlights * defocus * smoothstep(0.86, 0.98, m);
    if (boost > 0.0) {
        // A light is small: brighter than (nearly) every probe on two rings around it (10 and 24 px at the 1440 px preview,
        // scaled so export matches). An average let the borders of big blown areas (sunlit fabric, walls) pass,
        // which boosted a band along every edge and melted whole surfaces into white.
        vec2 rr = 10.0 * max(FR.x, FR.y) / 1440.0 / uRes;
        // Isolation on two rings (10 and 24 px at the 1440 px preview): 2nd-brightest of 8 probes per ring, so one or two
        // neighbouring lights (string lights) are allowed while any edge or corner of a large bright area covers more.
        // A light isolated already on the inner ring is a pinpoint; only on the outer one, a larger glowing spot.
        vec2 tS = vec2(0.0), tL = vec2(0.0);
        for (int i = 0; i < 16; i++) {
            float a = float(i / 2) * 0.785398 + 0.39;
            bool inner = i % 2 == 0;
            vec2 d = vec2(cos(a), sin(a)) * rr * (inner ? 1.0 : 2.4);
            float v = dot(texture(uImage, uv + d).rgb, vec3(0.2126, 0.7152, 0.0722));
            if (inner) tS = v > tS.x ? vec2(v, tS.x) : vec2(tS.x, max(tS.y, v));
            else tL = v > tL.x ? vec2(v, tL.x) : vec2(tL.x, max(tL.y, v));
        }
        float lc = dot(c, vec3(0.2126, 0.7152, 0.0722));
        float isoS = smoothstep(0.06, 0.22, lc - tS.y) * smoothstep(0.06, 0.22, lc - tL.y);
        float isoL = smoothstep(0.06, 0.22, lc - tL.y);
        // Real lights are far above what the photo stored (a frosted bulb ~130 kcd/m2, a filament ~7 Mcd/m2, against a
        // sky of 3-5 kcd/m2): pinpoints get up to ~70x, larger spots ~13x (spreading a light over its blur disc divides it
        // by the disc's area)
        // a half-float RAW develop already carries a light's headroom above white: expand only what is still missing
        lin *= 1.0 + boost * (12.0 * isoL + 60.0 * isoS) / max(1.0, max(lin.r, max(lin.g, lin.b)));
    }
    o = vec4(lin, coc);
}
