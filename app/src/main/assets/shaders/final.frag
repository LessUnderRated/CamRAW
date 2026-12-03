#version 300 es
// Pass 4: smooth mip blotches in blurred regions and put the sensor grain back, lateral CA, bloom/halation, vignetting, highlight roll-off, grain.
precision highp float;
uniform sampler2D uBokeh;
uniform sampler2D uSrc;      // for CoC (denoise mask)
uniform sampler2D uBloom;
uniform vec2 uRes;
uniform float uLateral;      // -1..1 lateral chromatic aberration
uniform float uBloomAmt;     // 0..1
uniform float uVignette;     // 0..1
uniform float uGrain;        // 0..1
uniform float uSeed;
uniform sampler2D uFlare;    // flare (ghosts, halo, sunstars, streak), quarter res
uniform float uFlareAmt;
uniform float uHaze;         // veiling glare (contrast loss from internal scatter)
uniform float uWarm;         // coating warmth 0..1
uniform float uDistort;      // radial distortion k (+ barrel, - pincushion)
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
    vec4 c0 = texture(uBokeh, uv);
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
        float w = (1.0 - smoothstep(0.15, 0.35, abs(cn - coc) / a)) * step(0.0, cn * coc);
        acc += w * texture(uBokeh, q).rgb; wsum += w; w2 += w * w;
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
vec3 shoulder(vec3 x) {
    float m = max(max(x.r, x.g), x.b);
    if (m <= 0.8) return x;
    vec3 per = mix(x, 0.8 + 0.2 * (1.0 - exp(-(x - 0.8) / 0.2)), step(0.8, x));
    vec3 hue = x * ((0.8 + 0.2 * (1.0 - exp(-(m - 0.8) / 0.2))) / m);
    return mix(hue, per, smoothstep(1.0, 2.5, m));
}
vec3 toSrgb(vec3 l) { l = clamp(l, 0.0, 1.0); return mix(l * 12.92, 1.055 * pow(l, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, l)); }

vec3 lutOf(sampler2D L, vec3 c) {
    c = clamp(c, 0.0, 1.0);
    float b = c.b * 31.0; float b0 = floor(b); float b1 = min(b0 + 1.0, 31.0);
    float x = 0.5 + c.r * 31.0, y = (0.5 + c.g * 31.0) / 32.0;
    vec3 s0 = texture(L, vec2((b0 * 32.0 + x) / 1024.0, y)).rgb;
    vec3 s1 = texture(L, vec2((b1 * 32.0 + x) / 1024.0, y)).rgb;
    return mix(s0, s1, b - b0);
}
vec3 lut(vec3 c) { return lutOf(uLut, c); }

// Colour Chrome: lower the luminance of saturated colours while keeping their chroma (Fortia-style depth).
vec3 colorChrome(vec3 c) {
    float mx = max(max(c.r, c.g), c.b), mn = min(min(c.r, c.g), c.b);
    float sat = mx > 1e-4 ? (mx - mn) / mx : 0.0;
    float l = dot(c, vec3(0.2126, 0.7152, 0.0722));
    float blue = smoothstep(0.04, 0.25, c.b - max(c.r, c.g));
    float k = 0.12 * uChrome * smoothstep(0.35, 0.8, sat) + 0.14 * uChromeBlue * blue * smoothstep(0.2, 0.6, sat);
    return c - vec3(l * k);          // shifts luminance only: the chroma vector (c - l) is unchanged
}

void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    if (uFlipY > 0.5) uv.y = 1.0 - uv.y;
    // radial distortion (barrel/pincushion), scaled so the frame stays filled
    if (abs(uDistort) > 1e-4) {
        vec2 d = (uv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
        float r2 = dot(d, d) / dot(vec2(0.5 * uRes.x / uRes.y, 0.5), vec2(0.5 * uRes.x / uRes.y, 0.5));
        uv = 0.5 + (uv - 0.5) * (1.0 + uDistort * r2) / (1.0 + max(uDistort, 0.0));
    }
    float coc = texture(uSrc, uv).a;
    vec2 cpos = uv - 0.5;
    vec2 dr = cpos * uLateral * 0.006;
    vec4 sf = smoothFetch(uv, coc);
    vec3 col = sf.rgb; float keep = sf.a;
    if (abs(uLateral) > 1e-3) {
        col.r = smoothFetch(uv + dr, texture(uSrc, uv + dr).a).r;
        col.b = smoothFetch(uv - dr, texture(uSrc, uv - dr).a).b;
    }
    col += uBloomAmt * 0.5 * texture(uBloom, uv).rgb;
    col += uFlareAmt * texture(uFlare, uv).rgb;
    col += uHaze * (0.025 + 0.35 * texture(uBloom, uv).rgb);          // veiling glare lifts shadows
    col *= mix(vec3(1.0), vec3(1.05, 1.0, 0.9), uWarm);
    vec2 f = cpos * vec2(uRes.x / uRes.y, 1.0) / (0.5 * length(vec2(uRes.x / uRes.y, 1.0)));
    float r2 = dot(f, f);
    float cos4 = 1.0 / pow(1.0 + r2 * 0.45, 2.0);
    col *= mix(1.0, cos4, uVignette);
    vec3 s;
    if (uAbs > 0.5) {
        s = addGrain(toSrgb(col), keep);                    // the film curve does the highlight roll-off
        vec3 base = lutOf(uLutBase, s);
        s = uSimAmt > 0.001 ? mix(base, lut(s), uSimAmt) : base;
        if (uChrome + uChromeBlue > 0.001) s = colorChrome(s);
    } else {
        s = addGrain(toSrgb(shoulder(col)), keep);
        if (uChrome + uChromeBlue > 0.001) s = colorChrome(s);
        if (uSimAmt > 0.001) s = mix(s, lut(s), uSimAmt);
    }
    float n = (hash(gl_FragCoord.xy + uSeed) + hash(gl_FragCoord.yx * 1.37 + uSeed) - 1.0);
    float lum = dot(s, vec3(0.299, 0.587, 0.114));
    s += n * uGrain * 0.09 * (0.35 + lum * (1.0 - lum) * 2.6);
    float ea = edgeAlpha();
    o = vec4(clamp(s, 0.0, 1.0) * ea, ea);   // premultiplied
}
