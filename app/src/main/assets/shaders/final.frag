#version 300 es
// Pass 4: smooth mip blotches in blurred regions and put the sensor grain back, lateral CA, bloom/halation, vignetting, highlight roll-off, grain.
precision highp float;
uniform sampler2D uBokeh;
uniform sampler2D uSrc;      // for CoC (denoise mask)
uniform sampler2D uBloom;
uniform sampler2D uStats;        // 1x1: whole-frame mean luminance (r) and border mean (g)
uniform sampler2D uFrameBok;     // whole-frame bokeh output (linear, mipmapped): what the filter mirrors back
uniform sampler2D uFrameBright;  // whole-frame bright pass: alpha = point-source map (clipped lights)
uniform float uFilterR;          // FILTER ghost: share of each light mirrored back (sensor x filter reflectance), 0 = none
uniform vec3 uFilterTint;        // residual-reflection colour of the filter coating
uniform float uFilterVeil;       // FILTER veiling glare, share of the mean scene luminance
uniform float uGhostBlur;        // ghost defocus radius in frame px: 2 x CoC at infinity
uniform float uHood;             // 1 hood on, 0 off
uniform float uWhiteT;          // RAW: the develop's shoulder white (RawDevelop.Output.whiteT, t-space); 1 = identity up to white
uniform float uGainOut;         // 1: write the Ultra HDR gain map (log2 of HDR / SDR over log2 uHdrMax) instead of the picture;
                                // 2: the picture undithered (RGBA16F target, 10-bit HEIC) with the linear HDR / SDR ratio in alpha
uniform float uHdrMax;          // largest HDR / SDR ratio in the gain map
uniform float uLightGain;        // clipped point light energy - 1, from HIGHLIGHTS (72 x highlights, as prep.frag)
uniform sampler2D uGlowA, uGlowB;   // the frame blurred on the 360 px soft buffers: sigma 1% and 2.5% of the long side
uniform vec2 uRes;
uniform float uLateral;      // -1..1 lateral chromatic aberration
uniform float uBloomAmt;     // 0..1
uniform float uVignette;     // optical vignetting at the corner, EV (LensMath)
uniform float uVigNat;       // tan^2 of the lens' half-diagonal angle: natural cos^4 falloff
uniform float uGrain;        // 0..1
uniform float uSeed;
// Lens ghosts, drawn per output pixel (they were drawn into a quarter-res buffer and stretched: big ghosts came out with
// stair-stepped rims). Per light (uLight*) and ghost table entry: an aperture-shaped image at m * (light - centre).
uniform int uGhostN;
uniform vec4 uGhost[10];     // m, size (share of the long side), weight, ring
uniform vec3 uGhostCol[10];
uniform float uGhostAmt;     // GHOSTS x coating reflectance
uniform float uHaloAmt;      // coating reflectance for ring entries (HALO)
uniform vec4 uGhostShape;    // blades (0 round), rotation, effective roundness, wide-open (1) .. stopped down (0)
uniform float uFlareAmt;
uniform float uHaze;         // veiling glare (contrast loss from internal scatter)
uniform float uWarm;         // coating warmth 0..1
// Light sources (FlareSources): x, y (frame uv), radius (share of the long side), energy; colour
uniform int uLightN;
uniform vec4 uLight[6];
uniform vec3 uLightCol[6];
uniform float uStars;        // sunstar strength (LensMath: stopped down, straight blades)
uniform float uStarN;        // spikes: blades if even, 2 x blades if odd
uniform float uStarRot;      // spike angle (at right angles to the blade edges)
uniform float uStarLen;      // spike scale per sqrt(light energy), share of the long side (LensMath STAR_K sqrt N)
uniform float uStreak;       // anamorphic streak
uniform float uDistort;      // published distortion / 100 (+ barrel, - pincushion), as SMIA TV distortion (Imatest, LensTip)
uniform float uFlipY;   // 1 when drawing straight to the window
// Film simulation: 32^3 LUT stored as a 1024x32 strip (blue slice along x), sRGB in -> sRGB out.
// Built by tools/filmsim/build_luts.py (relative to Fuji Provia, from abpy/FujifilmCameraProfiles, CC BY-NC-SA 4.0).
uniform sampler2D uLut;
uniform float uSimAmt;       // 0 = off .. 1 = full film simulation
uniform float uChrome;       // Color Chrome Effect: deeper tone in highly saturated colours (0 off, .5 weak, 1 strong)
uniform float uChromeBlue;   // Color Chrome FX Blue: the same for blues only
// RAW path: the photo is a linear-contrast develop, so the LUTs are the absolute ones (tone curve included) and
// Provia is the base look when no simulation is chosen (abpy: "intended to be applied to an image with linear contrast").
uniform float uAbs;
uniform sampler2D uLutBase;  // absolute Provia
// Sensor grain put back where the blur removed it (NoiseProfile: measured from the photo itself).
// A real lens blurs before the sensor, so the sensor's grain is the same at every depth; blurring the photo instead
// wipes its grain out of the background. Google's portrait mode re-adds measured noise for this reason
// (Wadhwa et al. 2018, sec. 6); the measurement/synthesis follows AV1 film grain (strength per brightness, grain size).
uniform sampler2D uGrainTex; // periodic unit-variance grain tile: r = luma, g = B-Y, b = R-Y (128 + 32 v)
uniform float uGrainScale;   // tile uv per output pixel (source px per output px / tile size)
uniform float uNoiseY[8];    // luma grain sd per brightness bin (sRGB-encoded values)
uniform float uNoiseC;       // chroma grain sd
uniform float uSrcPx;        // source pixels per output pixel
uniform vec2 uGrainArea;     // correlation area (px^2) of the luma / chroma grain
uniform float uNoiseAmt;     // 0 = off
out vec4 o;
// Crop rendering (effect infograph): this target is the part uFrame (x, y, w, h in frame uv) of the frame, whose full
// size at this pixel density is uFrameRes. Unset (0): the target is the whole frame.
uniform vec4 uFrame;
uniform vec2 uFrameRes;
vec4 frameRect() { return uFrame.z > 0.0 ? uFrame : vec4(0.0, 0.0, 1.0, 1.0); }
vec2 frameRes() { return uFrameRes.x > 0.0 ? uFrameRes : uRes; }
vec2 toFrame(vec2 uv) { vec4 F = frameRect(); return F.xy + uv * F.zw; }
// The whole frame's prep; the same texture as uSrc unless rendering a crop. (HAZE's light level: uStats; BLOOM's glow: uGlowA/B.)
uniform sampler2D uFrameSrc;

// Soft transparent edges when drawing to the camera screen (window origin is bottom-left).
uniform vec2 uFade;      // (bottom, top) fade heights as a fraction of the view; 0 = none
float edgeAlpha() {
    float y = gl_FragCoord.y / uRes.y;
    float a = 1.0;
    if (uFade.x > 0.0) a *= smoothstep(0.0, uFade.x, y);
    if (uFade.y > 0.0) a *= smoothstep(0.0, uFade.y, 1.0 - y);
    return a;
}

float hash(vec2 p) { p = fract(p * vec2(443.897, 441.423)); p += dot(p, p.yx + 19.19); return fract((p.x + p.y) * p.x); }

// The bokeh pass reads colour from a mip level sized to its tap spacing; at large blur the level's texels show as faint
// blotches about a tenth of the blur radius across (the photo's grain, averaged into a coarser pattern). Smooth them
// over that scale, only with neighbours at the same blur, so in-focus edges next to the background stay put.
// Returns rgb and (alpha) the share of the photo's grain variance left after the gather and this smoothing.
vec4 smoothFetch(vec2 uv, float coc) {
    vec4 c0 = textureLod(uBokeh, uv, 0.0);      // base level: the whole-frame bokeh is mipmapped for the FILTER ghost
    vec3 c = c0.rgb;
    float a = abs(coc);
    if (a < 1.5) return c0;
    float rad = clamp(0.1 * a, 1.0, 12.0);
    vec3 acc = c; float wsum = 1.0, w2 = 1.0;
    for (int i = 0; i < 12; i++) {
        float t = (float(i) + 0.5) / 12.0;
        float ang = float(i) * 2.39996;
        vec2 q = uv + vec2(cos(ang), sin(ang)) * rad * sqrt(t) / uRes;
        float cn = texture(uSrc, q).a;
        vec3 cq = textureLod(uBokeh, q, 0.0).rgb;
        // only similar colours: the blotches are faint, the edge of a bright bokeh disc is not (real discs are hard-edged,
        // 10-90% edge ~3-6% of the radius on LensTip crops)
        vec3 dc = cq - c; float sc = 0.08 * (dot(c, vec3(0.333)) + 0.03);
        float w = (1.0 - smoothstep(0.15, 0.35, abs(cn - coc) / a)) * step(0.0, cn * coc) * exp(-dot(dc, dc) / (sc * sc));
        acc += w * cq; wsum += w; w2 += w * w;
    }
    float t = smoothstep(1.5, 6.0, a);
    // mix of the pixel and a weighted mean that contains it (weight 1): independent neighbours, same grain left
    float k = c0.a * ((1.0 - t) * (1.0 - t) + t * t * w2 / (wsum * wsum) + 2.0 * t * (1.0 - t) / wsum);
    return vec4(mix(c, acc / wsum, t), k);
}

// [keep]: share of the grain's variance the blur left (from the bokeh gather); the rest is put back, so the grain is
// the same at every depth - also just off the focus plane, where a blur of a pixel or two already averages it away.
vec3 addGrain(vec3 s, float keep) {
    if (uNoiseAmt <= 0.0 || keep > 0.999) return s;
    vec2 m = vec2(sqrt(max(1.0 - keep, 0.0)) * uNoiseAmt);
    vec3 g = (texture(uGrainTex, gl_FragCoord.xy * uGrainScale).rgb * 255.0 - 128.0) / 32.0;
    float x = clamp(dot(s, vec3(0.2126, 0.7152, 0.0722)) * 8.0 - 0.5, 0.0, 7.0);
    int i0 = int(floor(x)); int i1 = min(i0 + 1, 7);
    float sy = mix(uNoiseY[i0], uNoiseY[i1], x - float(i0));
    float ny = g.r * sy * m.x, ncb = g.g * uNoiseC * m.y, ncr = g.b * uNoiseC * m.y;
    return s + vec3(ny + ncr, ny - (0.2126 * ncr + 0.0722 * ncb) / 0.7152, ny + ncb);
}

// Highlight shoulder on the brightest channel (hue kept: a lamp-lit red stays red instead of each channel clipping on its
// own towards pink/white); only genuine over-white energy (boosted lights) fades to a white core, as on film/sensor.
// Light above white (boosted bokeh lights, bloom, flare, RAW headroom): kept at its hue just over white, turning white
// only when far over (as an overexposed light's core does). Identity up to white: the old knee at 0.8 dimmed every
// near-white pixel of the photo with all effects off (JPEG white -> 246/255), and the RAW path clipped per channel
// before the film LUT (sodium orange -> yellow).
vec3 shoulder(vec3 x) {
    float m = max(max(x.r, x.g), x.b);
    if (m <= 1.0) return x;
    return mix(x / m, min(x, vec3(1.0)), smoothstep(1.0, 3.0, m));
}
// The RAW develop's own highlight shoulder (RawDevelop.develop pack(): extended Reinhard on the brightest channel from
// 0.5, reaching white at the picture's white point; hue kept) - the half-float develop arrives before it, so the SDR
// picture is the develop's as before and the HDR save has the highlights it compressed.
// PATH TO WHITE: the shoulder scales all three channels by the brightest one's compression, which keeps a colour's
// saturation - so every red brighter than white came out as the same flat, fully saturated red (lamp-lit fabric lost
// its texture: "neon"). Film, sensors and display transforms let colours over white run towards white instead:
// darktable's sigmoid desaturates bright colourful pixels "along spectral lines" and degrades "even the brightest and
// most pure inputs ... smoothly to achromatic at the high end" to avoid "flat-looking patches". Here: none in the
// lower half (log) of the range over white, then mixing towards the achromatic colour of the same brightest channel,
// 3/4 of the way at the picture's white point (all the way doubled the share at white on the s10 test RAW at +6 EV).
vec3 rawShoulder(vec3 c) {
    const float S = 0.5;
    float wT = max(uWhiteT, 1.0);
    float mx = max(max(c.r, c.g), c.b);
    if (mx <= S) return c;
    float t = (mx - S) / (1.0 - S);
    float y = t >= wT ? 1.0 : S + (1.0 - S) * t * (1.0 + t / (wT * wT)) / (1.0 + t);
    vec3 o = c * (y / mx);
    float wMax = S + (1.0 - S) * wT;                        // the brightest value the picture holds
    if (mx > 1.0 && wMax > 1.0) {
        float L = log2(wMax);
        o = mix(o, vec3(y), 0.6 * smoothstep(0.6 * L, L, log2(mx)));
    }
    return o;
}
float lumaL(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
vec3 toSrgb(vec3 l) { l = clamp(l, 0.0, 1.0); return mix(l * 12.92, 1.055 * pow(l, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, l)); }

// Per-source effects at full resolution: sunstar (diffraction at the blade edges: a spike at right angles to each edge,
// intensity falling as 1/r^2 along it, red reaching a little further than blue), anamorphic streak (thin horizontal
// line, long tail), and veiling glare near the source (falling as 1/r^2). Pixels of the frame at this density.
// Vignetting (natural cos^4 + optical, corner EV rising as r^3) at frame point p. It belongs to the image-forming light
// of each scene point: the picture is multiplied by it at its own pixel, while ghosts, sunstars and glare - other paths
// of a light's rays through the lens - take it at their SOURCE (the light the lens gathers from there) and are added
// after (Hullin et al. 2011 / Lee & Eisemann 2013 trace each ghost path through the stop on its own).
float vigAt(vec2 p, vec2 FR) {
    float fa = FR.x / FR.y;
    vec2 f = (p - 0.5) * vec2(fa, 1.0) / (0.5 * length(vec2(fa, 1.0)));
    float r2 = dot(f, f);
    return exp2(-uVignette * r2 * sqrt(r2)) / ((1.0 + uVigNat * r2) * (1.0 + uVigNat * r2));
}

vec3 lightsFx(vec2 fu, vec2 FR) {
    vec3 acc = vec3(0.0);
    float L = max(FR.x, FR.y);
    vec2 p = fu * FR;
    for (int s = 0; s < 6; s++) {
        if (s >= uLightN) break;
        vec2 v = p - uLight[s].xy * FR;
        float E = uLight[s].w * vigAt(uLight[s].xy, FR); float rs = uLight[s].z * L; vec3 sc = uLight[s].w > 0.0 ? uLightCol[s] : vec3(0.0);
        float r = length(v);
        if (uStars > 0.001 && uStarN >= 2.0) {
            // spike scale rho = STAR_K sqrt(N) (uStarLen) x sqrt(E): edge diffraction falls off as (rho / (a + rho))^2, so
            // a spike is seen to ~8 rho (down to ~1% over the background) - for the sun ~30% of the frame at f/11, ~35% at f/16, as real
            // sunstars; red diffracts farther than blue (longer tips, warm) - per channel ~ sqrt(lambda)
            vec3 len = uStarLen * L * sqrt(E) * vec3(1.08, 1.0, 0.92);
            float w = max(0.6, L / 2400.0);
            int n = int(uStarN + 0.5);
            for (int k = 0; k < 22; k++) {
                if (k >= n) break;
                float a = uStarRot + 6.2831853 * float(k) / float(n);
                vec2 dir = vec2(cos(a), sin(a));
                float along = dot(v, dir);
                if (along <= 0.0) continue;
                float perp = abs(v.x * dir.y - v.y * dir.x);
                float wid = w * (1.0 + 1.5 * len.g / (along + len.g));    // a ray is broad at the light, a hairline at its tip
                vec3 tail = len / (along + len);
                acc += uStars * 0.9 * sc * exp(-perp * perp / (wid * wid)) * tail * tail * smoothstep(0.3 * rs, rs, along);
            }
        }
        if (uStreak > 0.001) {
            // ANAMORPHIC STREAK (SIRUI 50/1.8 1.33x, Fstoppers stills): from a small intense light, a saturated blue band
            // ~1.5% of the frame thick (flat-topped, soft edges) at the light's height (linear RGB ~0, 0.4, 1) over a thin
            // bright core. The streak is the light's own image smeared sideways, so a LARGE bright area (a screen, a
            // window) gives a band as tall as itself with its light spread over that height - a broad faint glow, never a
            // hairline: drawing every source as a thin line put crisp lines across screens and windows
            // brightest at the light, fading and thinning toward the frame's left and right edges (~1/5 a frame away)
            float xr = abs(v.x) / (0.3 * L);
            float along = 1.0 / (1.0 + xr * xr);
            float h0 = 0.0075 * L;
            float hs = max(h0, rs);                                        // the band is at least as tall as the light
            float hw = hs * (0.3 + 0.7 * along);                           // half of the band's FWHM, tapering
            float yb = abs(v.y) / hw;
            float band = exp(-yb * yb * yb) * (h0 / hs);                   // flat top, soft edges; energy over the height
            float t0 = max(0.7, L / 1800.0), th = max(t0, rs);
            float core = exp(-v.y * v.y / (th * th)) * (t0 / th) / pow(1.0 + abs(v.x) / (0.03 * L), 2.0);
            float Es = sqrt(min(E, 16.0) / 4.0);
            // only strong lights throw the band (stage lights, the sun); small background lights don't (Fujilove night
            // samples: oval bokeh, no streaks) - they keep the faint core
            float strong = smoothstep(1.0, 6.0, E);
            acc += uStreak * Es * (0.45 * strong * band * along * vec3(0.04, 0.4, 1.0) + 1.2 * core * vec3(0.35, 0.6, 1.0));
        }
        if (uHaze > 0.001) acc += uHaze * 0.05 * min(E, 16.0) * sc * vec3(0.95, 1.0, 1.08) / (1.0 + (r / (0.1 * L)) * (r / (0.1 * L)));
    }
    return acc;
}

// FILM GRAIN, sized and scaled as on film (datasheet diffuse RMS granularity, Selwyn's law sigma ~ 1/aperture):
// GRAIN film 1 = Tri-X 400 (RMS 17) ~ sigma 0.07 per pixel at mid-grey on a 4000 px frame, proportionally less per pixel
// on smaller outputs (the same grain, averaged), so preview and export look alike. Grain clumps ~8 um on a 36 mm frame
// (~4500 px): above that the grain is spatially correlated over several pixels. Mid-tones strongest, none in clipped
// white or black; colour film grain is mostly common to the three layers (correlation ~0.75), blue noisier (Kodak VISION3
// data, Portra scans). Keyed to frame pixels, so a crop shows the same statistics as the whole.
float gauss3(vec2 q) { return (hash(q) + hash(q * 1.37 + 11.3) + hash(q.yx * 0.71 + 5.1) - 1.5) * 2.0; }
float gridNoise(vec2 q, float salt) {
    vec2 i = floor(q), t = q - i; t = t * t * (3.0 - 2.0 * t);
    return mix(mix(gauss3(i + salt), gauss3(i + vec2(1.0, 0.0) + salt), t.x), mix(gauss3(i + vec2(0.0, 1.0) + salt), gauss3(i + 1.0 + salt), t.x), t.y) * 1.6;
}
vec3 filmGrain(vec2 fu, vec2 FR, vec3 s) {
    float L = max(FR.x, FR.y), Lc = 4500.0;
    vec2 px = floor(fu * FR) + uSeed;
    vec3 n;
    if (L > Lc) {                                    // finer than the grain: interpolated grain cells
        vec2 q = fu * FR * (Lc / L);
        n = vec3(gridNoise(q, 0.0), gridNoise(q, 37.0), gridNoise(q, 71.0));
    } else n = vec3(gauss3(px), gauss3(px + 17.0), gauss3(px + 43.0));
    vec3 g = 0.866 * vec3(n.x) + 0.5 * vec3(n.y, n.z, 0.5 * (n.y + n.z)) * vec3(1.0, 1.0, 1.3);
    float sigma = uGrain * 0.07 * min(L, Lc) / 4000.0;
    float l = clamp(dot(s, vec3(0.2126, 0.7152, 0.0722)), 0.0, 1.0);
    return g * sigma * pow(clamp(4.0 * l * (1.0 - l), 0.0, 1.0), 0.7);
}

vec3 lutOf(sampler2D L, vec3 c) {
    c = clamp(c, 0.0, 1.0);
    float b = c.b * 31.0; float b0 = floor(b); float b1 = min(b0 + 1.0, 31.0);
    float x = 0.5 + c.r * 31.0, y = (0.5 + c.g * 31.0) / 32.0;
    vec3 s0 = texture(L, vec2((b0 * 32.0 + x) / 1024.0, y)).rgb;
    vec3 s1 = texture(L, vec2((b1 * 32.0 + x) / 1024.0, y)).rgb;
    return mix(s0, s1, b - b0);
}
vec3 lut(vec3 c) { return lutOf(uLut, c); }

// Colour Chrome (Fujifilm): saturated colours get darker, deeper tones while their colour stays. Lightness-only change
// in CIELAB (a*, b* kept, as Fuji keeps chroma), coefficients fitted to Fujifilm X100V in-camera on/off pairs (same
// frame): Color Chrome Effect Strong dL* = -0.30 max(0, C* - 10) (1 - L*/100) (reds, oranges, yellows, greens; blues
// untouched), Weak half -> 1.6 dE from Fuji's output where it changed (3.3 without); Color Chrome FX Blue Strong
// dL* = -0.40 max(0, C* - 5) for blue hues (h 230-310), Weak half -> 1.6 dE (6.3 without). [c] sRGB-encoded.
vec3 colorChrome(vec3 c) {
    vec3 lin = mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(0.04045, c));
    vec3 xyz = mat3(0.4124, 0.2126, 0.0193, 0.3576, 0.7152, 0.1192, 0.1805, 0.0722, 0.9505) * lin;
    vec3 W = vec3(0.9505, 1.0, 1.089);
    vec3 t = xyz / W;
    vec3 f = mix(t / 0.12842 + 0.13793, pow(max(t, vec3(0.0)), vec3(1.0 / 3.0)), step(0.008856, t));
    float L = 116.0 * f.y - 16.0, A = 500.0 * (f.x - f.y), B = 200.0 * (f.y - f.z);
    float C = length(vec2(A, B));
    float h = degrees(atan(B, A)); if (h < 0.0) h += 360.0;
    float blue = smoothstep(215.0, 235.0, h) * (1.0 - smoothstep(300.0, 320.0, h));
    float dL = -uChrome * 0.30 * max(0.0, C - 10.0) * (1.0 - L / 100.0) * (1.0 - blue)
               - uChromeBlue * 0.40 * max(0.0, C - 5.0) * blue;
    if (dL > -1e-3) return c;
    float fy = (max(L + dL, 0.0) + 16.0) / 116.0;
    vec3 fn = vec3(fy + A / 500.0, fy, fy - B / 200.0);
    vec3 xn = mix((fn - 0.13793) * 0.12842, fn * fn * fn, step(0.2069, fn)) * W;
    vec3 l2 = max(mat3(3.2406, -0.9689, 0.0557, -1.5372, 1.8758, -0.2040, -0.4986, 0.0415, 1.0570) * xn, vec3(0.0));
    return mix(l2 * 12.92, 1.055 * pow(l2, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, l2));
}

float ghostPolyR(vec2 u) {
    float nb = uGhostShape.x;
    if (nb < 3.0) return 1.0;
    float seg = 6.2831853 / nb;
    float k = mod(atan(u.y, u.x) - uGhostShape.y, seg) - 0.5 * seg;
    return mix(cos(0.5 * seg) / cos(k), 1.0, uGhostShape.z);
}

/**
 * Ghosts at full resolution. Each is a defocused image of the aperture (Lee & Eisemann 2013; Zeiss, Blahnik & Voelker):
 * its light spread evenly over its area, a soft rim (the ghost is itself out of focus: ~4% of its radius, never under
 * 1.5 px), wide open a gentle brightening toward the rim (caustic), and lateral colour at the edge. Ring entries (HALO):
 * a strongly defocused ghost seen as a thin arc.
 */
vec3 ghostsFx(vec2 fu, vec2 FR) {
    if (uGhostN == 0 || uLightN == 0) return vec3(0.0);
    float L = max(FR.x, FR.y);
    vec2 ar = FR / L;                                        // frame uv -> units of the long side
    vec3 acc = vec3(0.0);
    for (int s = 0; s < 6; s++) {
        if (s >= uLightN) break;
        vec2 off = uLight[s].xy - 0.5;
        float E = uLight[s].w * vigAt(uLight[s].xy, FR);
        if (E <= 0.0) continue;
        float central = 1.0 - 0.8 * clamp(length(off * ar) / 0.6, 0.0, 1.0);
        float rsrc = uLight[s].z;                                // the light's radius, share of the long side
        for (int g = 0; g < 10; g++) {
            if (g >= uGhostN) break;
            vec4 G = uGhost[g];
            float R = G.y;
            // RIM: a ghost is the aperture's image convolved with the light's own image through that reflection path
            // (scaled by |m|), so a light of radius a blurs the rim over +-|m| a; the path's aberrations soften it
            // further (here at least 6% of the radius, and never under 3 px). A sharp 1-2 px rim reads as a cut-out.
            float a = abs(G.x) * rsrc;
            float soft = clamp(max(max(0.06, 3.0 / (R * L)), a / R), 0.0, 0.9);   // rim half-width, share of R
            float wr = max(max(0.04, 3.0 / (R * L)), a / R);       // HALO ring: a thin arc, widened by the light's size
            vec2 d = (fu - (0.5 + G.x * off)) * ar;
            float r = length(d);
            if (r > R * (1.0 + (G.w > 0.5 ? 3.0 * wr : soft)) * 1.09) continue;
            vec2 u = r > 1e-6 ? d / r : vec2(1.0, 0.0);
            float e = r / (R * ghostPolyR(u));
            vec3 shape; float k;
            if (G.w > 0.5) {
                // HALO (ring flare): a strongly defocused ghost spreads its light over a ring a large share of the frame
                // across, so only a dominant, very bright light shows one (the sun; rarely a street light). Only the
                // largest light (sources come sorted by area), from ~1.4% of the long side in radius, full by ~3.5%.
                if (s > 0) continue;
                float dominant = smoothstep(2.0, 12.0, uLight[s].w);
                if (dominant <= 0.0) continue;
                // lateral colour at the rim: red a little outside, blue a little inside
                vec3 disp = vec3(1.0 + 0.2 * smoothstep(1.0 - 2.0 * soft, 1.0 + soft, e), 1.0, 1.0 + 0.2 * (1.0 - smoothstep(0.6, 1.0 - soft, e)));
                shape = dominant * exp(-(e - 1.0) * (e - 1.0) / (wr * wr)) * disp;
                k = uHaloAmt * 2e-4 / R;
            } else {
                // DISPERSION: a ghost's path crosses the glass several times, so its red and blue images differ in size -
                // rainbow-edged ghosts (XF33 f/16 into the sun, Planar 1.4/50: photographyblog, phillipreeve). Per ghost
                // a fixed amount and sign (from its table entry, so a lens keeps its own), up to +-12% of the radius (at 7% the
                // soft rim hid it).
                float chr = fract(sin(G.x * 127.1 + G.z * 311.7) * 43758.5453) * 2.0 - 1.0;
                vec3 ec = e / (1.0 + 0.12 * chr * vec3(1.0, 0.0, -1.0));
                vec3 inside = 1.0 - smoothstep(vec3(1.0 - soft), vec3(1.0 + soft), ec);
                vec3 em = min(ec, vec3(1.0));
                shape = inside * (1.0 + 0.6 * uGhostShape.w * em * em * em * em);
                // the same light energy over the wider footprint when the light's image is a sizeable share of the ghost;
                // a large clipped source (the sun) is far brighter than its area says - ghosts of the sun at f/11 are
                // strong (RF85 / XF33 / XF50 samples) while a street lamp's stay faint: x (1 + E / 4)
                k = uGhostAmt * 5e-6 / (R * R + a * a) * (1.0 + 0.25 * E);
            }
            acc += k * E * central * G.z * shape * uGhostCol[g] * uLightCol[s];
        }
    }
    return acc;
}

// The soft buffers (glow, bloom: 360 px on the long side) enlarged to the output with a cubic B-spline in 4 bilinear taps
// (Sigg & Hadwiger, GPU Gems 2 ch. 20): bilinear enlargement ~10x is only piecewise linear, its creases show as faint
// diamonds / bands in smooth glow around lights.
vec4 textureSmooth(sampler2D t, vec2 uv) {
    vec2 ts = vec2(textureSize(t, 0));
    vec2 p = uv * ts - 0.5; vec2 f = fract(p); vec2 i = p - f;
    vec2 f2 = f * f, f3 = f2 * f;
    vec2 w0 = (-f3 + 3.0 * f2 - 3.0 * f + 1.0) / 6.0, w1 = (3.0 * f3 - 6.0 * f2 + 4.0) / 6.0;
    vec2 w2 = (-3.0 * f3 + 3.0 * f2 + 3.0 * f + 1.0) / 6.0, w3 = f3 / 6.0;
    vec2 g0 = w0 + w1, g1 = w2 + w3;
    vec2 c0 = (i - 0.5 + w1 / g0) / ts, c1 = (i + 1.5 + w3 / g1) / ts;
    return g0.y * (g0.x * textureLod(t, c0, 0.0) + g1.x * textureLod(t, vec2(c1.x, c0.y), 0.0))
         + g1.y * (g0.x * textureLod(t, vec2(c0.x, c1.y), 0.0) + g1.x * textureLod(t, c1, 0.0));
}

// Light energy at frame point g for the filter ghost: the rendered (linear) image, and for clipped point lights - stored
// as white, really 5-11 stops brighter - the energy HIGHLIGHTS puts back (up to ~60x), whether in focus or not.
vec3 ghostSrc(vec2 g, float lod) {
    vec3 b = textureLod(uFrameBok, g, lod).rgb;
    float hot = textureLod(uFrameBright, g, max(lod - 2.0, 0.0)).a;
    // the point-source map is quarter resolution: below its scale take the light's shape from the full-resolution frame
    // (its clipped pixels) and only where it is from the map - else a small light's mirror image is a 4x4-texel blob
    if (lod < 2.0) {
        float clip = smoothstep(0.9, 0.99, max(b.r, max(b.g, b.b)));
        hot = mix(clip * smoothstep(0.02, 0.2, hot), hot, 0.5 * lod);
    }
    return max(b, min(b, vec3(1.0)) * (1.0 + uLightGain * hot));
}
// FILTER ghost: point-mirrored through the frame centre, defocused by 2K (a disc: centre + ring of 8 prefiltered taps)
vec3 filterGhost(vec2 fu, vec2 FR) {
    vec2 g = 1.0 - fu;
    vec2 ts = vec2(textureSize(uFrameBok, 0));
    float r = uGhostBlur * ts.x / FR.x;                 // in frame-bokeh texels
    float lod = clamp(log2(max(0.5 * r, 1.0)), 0.0, 8.0);
    vec3 acc = ghostSrc(g, r > 1.5 ? lod : 0.0); float n = 1.0;
    if (r > 1.5) for (int i = 0; i < 8; i++) {
        float a = float(i) * 0.7854;
        acc += ghostSrc(g + 0.66 * r * vec2(cos(a), sin(a)) / ts, lod); n += 1.0;
    }
    return uFilterR * uFilterTint * vigAt(g, FR) * acc / n;   // the mirrored light, vignetted where it comes from
}

void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    if (uFlipY > 0.5) uv.y = 1.0 - uv.y;
    vec4 F = frameRect(); vec2 FR = frameRes(); float fa = FR.x / FR.y;
    vec2 fu = toFrame(uv);
    // radial distortion (barrel/pincushion), scaled so the frame stays filled; in frame coordinates
    if (abs(uDistort) > 1e-4) {
        vec2 d = (fu - 0.5) * vec2(fa, 1.0);
        float r2 = dot(d, d) / dot(vec2(0.5 * fa, 0.5), vec2(0.5 * fa, 0.5));
        // one radial coefficient that reproduces the published SMIA TV figure on this frame: k = 1.03 (A^2+1)/A^2 * D
        // (1.44 D for 3:2, 1.56 D for 4:3; solved for Imatest's 98% box)
        float A = max(fa, 1.0 / fa);
        float k = uDistort * 1.03 * (A * A + 1.0) / (A * A);
        fu = 0.5 + (fu - 0.5) * (1.0 + k * r2) / (1.0 + max(k, 0.0));
        uv = (fu - F.xy) / F.zw;
    }
    float coc = texture(uSrc, uv).a;
    vec2 cpos = fu - 0.5;
    // lateral CA as Imatest / LensTip measure it: red-blue separation in % of the distance from the centre; LATERAL 1 =
    // 0.3% (worse than the worst lenses measured, ~0.2%; good lenses 0.02-0.05%)
    vec2 dr = cpos * uLateral * 0.0015 / F.zw;
    vec4 sf = smoothFetch(uv, coc);
    vec3 col = sf.rgb; float keep = sf.a;
    if (abs(uLateral) > 1e-3) {
        col.r = smoothFetch(uv + dr, texture(uSrc, uv + dr).a).r;
        col.b = smoothFetch(uv - dr, texture(uSrc, uv - dr).a).b;
    }
    // BLOOM: lens glow - spherical aberration wide open sends a share of every point's light into a soft halo around it
    // (Nikon 58/1.4 "quite a bit of glow" at f/1.4, much less by f/2: phillipreeve.net). Energy-conserving: a share of
    // the picture is replaced by its blur (Gaussians of sigma 1% and 2.5% of the frame, made on the fixed 360 px soft
    // buffers: the same share of the frame at any resolution - read from the mip pyramid at a fractional level the kernel
    // changed shape with the output size, the preview glowing ~2x wider than the export), so bright areas bleed into
    // dark ones and contrast drops; uBloomAmt fades as the lens is
    // stopped down (LensMath). Lights carry more energy than an 8-bit photo holds: their bloom comes from the bright
    // pass (colour of the light, above-white energy).
    vec4 bl = textureSmooth(uBloom, fu);
    vec3 glow = 0.55 * textureSmooth(uGlowA, fu).rgb + 0.45 * textureSmooth(uGlowB, fu).rgb;
    col = mix(col, glow, 0.3 * uBloomAmt) + uBloomAmt * 0.6 * bl.rgb;
    // VIGNETTING on the image-forming light (picture + its glow) at its own pixel; the flare below is added after it,
    // each part weighted by the vignetting at its source - not darkened where it lands (lensfun's model: vignetting is
    // a function of the position on the distorted sensor image, so by output-pixel radius after the distortion remap)
    col *= vigAt(fu, FR);
    col += uFlareAmt * (ghostsFx(fu, FR) + lightsFx(fu, FR));
    if (uFilterR > 0.0) col += uFlareAmt * filterGhost(fu, FR);
    // HAZE: veiling glare (ISO 9358): stray light spread over the whole frame, a share of the scene's mean luminance -
    // 0.2-2% for good lenses, up to ~10% for poor ones (HAZE 1 = 8%) - plus more near each light (lightsFx)
    // Half of that light comes from outside the frame (ISO 18844's white field is 1.41x the frame width), lit like the
    // frame's border; a HOOD keeps 30% of it (an estimate - see Accessory). A FILTER adds its own (Imatest: +0.17%).
    vec2 st = texture(uStats, vec2(0.5)).rg;      // mean luminance of the vignetted frame and of its border (stats.frag)
    float Lm = st.x, Lb = st.y;
    float veil = uHaze * 0.08 * (0.5 * Lm + 0.5 * Lb * (uHood > 0.5 ? 0.3 : 1.0)) + uFlareAmt * uFilterVeil * Lm;
    col += veil * vec3(0.97, 1.0, 1.05);
    // WARMTH (the glass' own transmission) after the flare: ghosts and veil pass through the same glass
    // WARMTH: + a blue cut like yellowed (thoriated) glass, 1 = (1, 0.97, 0.8) ~ +40 mired; - the opposite
    col *= uWarm >= 0.0 ? vec3(1.0, 1.0 - 0.03 * uWarm, 1.0 - 0.2 * uWarm) : vec3(1.0 + 0.2 * uWarm, 1.0 + 0.03 * uWarm, 1.0);
    vec3 sdr = uAbs > 0.5 ? rawShoulder(col) : shoulder(col);
    // ULTRA HDR gain map: how much brighter than the SDR picture the scene is here (highlights the shoulder
    // compressed, boosted lights, bloom, flare), log-encoded 0..1 over 1..uHdrMax (Gainmap ratioMin 1, gamma 1)
    float gain = clamp(lumaL(max(col, vec3(0.0))) / max(lumaL(sdr), 1e-4), 1.0, uHdrMax);
    if (uGainOut > 0.5 && uGainOut < 1.5) {
        o = vec4(vec3(log2(gain) / log2(uHdrMax)), 1.0);
        return;
    }
    vec3 s;
    if (uAbs > 0.5) {
        s = addGrain(toSrgb(sdr), keep);                    // the develop's shoulder (the LUT takes 0..1)
        vec3 base = lutOf(uLutBase, s);
        s = uSimAmt > 0.001 ? mix(base, lut(s), uSimAmt) : base;
        if (uChrome + uChromeBlue > 0.001) s = colorChrome(s);
    } else {
        s = addGrain(toSrgb(sdr), keep);
        if (uChrome + uChromeBlue > 0.001) s = colorChrome(s);
        if (uSimAmt > 0.001) s = mix(s, lut(s), uSimAmt);
    }
    if (uGrain > 0.001) s += filmGrain(fu, FR, s);
    // 10-bit output: the finished SDR picture (sRGB-encoded) without the 8-bit dither, and the same HDR / SDR ratio the
    // Ultra HDR gain map carries (unquantised), so HDR = linear(s) * gain - the look identical to the Ultra HDR save
    if (uGainOut > 1.5) { o = vec4(clamp(s, 0.0, 1.0), gain); return; }
    // DITHER: triangular (TPDF) noise of +-1 code value before the 8-bit target, so faint smooth gradients - a ghost's
    // soft rim, glow, haze on a dark sky - don't quantise into visible contour steps (as Unity's final pass dithers)
    vec2 dq = gl_FragCoord.xy + fract(uSeed * 7.31) * 113.0;
    s += (hash(dq) + hash(dq + 57.3) - 1.0) / 255.0;
    float ea = edgeAlpha();
    o = vec4(clamp(s, 0.0, 1.0) * ea, ea);   // premultiplied
}
