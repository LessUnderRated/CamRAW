#version 300 es
// Pass 4: denoise blurred regions, lateral CA, bloom/halation, vignetting, highlight roll-off, grain.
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

vec3 smoothFetch(vec2 uv, float k) {
    vec3 c = texture(uBokeh, uv).rgb;
    if (k < 0.01) return c;
    vec2 t = 1.0 / uRes;
    vec3 n = texture(uBokeh, uv + vec2(t.x, 0.0)).rgb + texture(uBokeh, uv - vec2(t.x, 0.0)).rgb
           + texture(uBokeh, uv + vec2(0.0, t.y)).rgb + texture(uBokeh, uv - vec2(0.0, t.y)).rgb;
    vec3 dgl = texture(uBokeh, uv + t).rgb + texture(uBokeh, uv - t).rgb
             + texture(uBokeh, uv + vec2(t.x, -t.y)).rgb + texture(uBokeh, uv + vec2(-t.x, t.y)).rgb;
    vec3 blur = (4.0 * c + 2.0 * n + dgl) / 16.0;
    return mix(c, blur, k);
}

vec3 shoulder(vec3 x) { return mix(x, 0.8 + 0.2 * (1.0 - exp(-(x - 0.8) / 0.2)), step(0.8, x)); }
vec3 toSrgb(vec3 l) { l = clamp(l, 0.0, 1.0); return mix(l * 12.92, 1.055 * pow(l, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, l)); }

void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    if (uFlipY > 0.5) uv.y = 1.0 - uv.y;
    // radial distortion (barrel/pincushion), scaled so the frame stays filled
    if (abs(uDistort) > 1e-4) {
        vec2 d = (uv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
        float r2 = dot(d, d) / dot(vec2(0.5 * uRes.x / uRes.y, 0.5), vec2(0.5 * uRes.x / uRes.y, 0.5));
        uv = 0.5 + (uv - 0.5) * (1.0 + uDistort * r2) / (1.0 + max(uDistort, 0.0));
    }
    float k = smoothstep(1.5, 6.0, abs(texture(uSrc, uv).a));
    vec2 cpos = uv - 0.5;
    vec2 dr = cpos * uLateral * 0.006;
    vec3 col;
    col.r = smoothFetch(uv + dr, k).r;
    col.g = smoothFetch(uv, k).g;
    col.b = smoothFetch(uv - dr, k).b;
    col += uBloomAmt * 0.5 * texture(uBloom, uv).rgb;
    col += uFlareAmt * texture(uFlare, uv).rgb;
    col += uHaze * (0.025 + 0.35 * texture(uBloom, uv).rgb);          // veiling glare lifts shadows
    col *= mix(vec3(1.0), vec3(1.05, 1.0, 0.9), uWarm);
    vec2 f = cpos * vec2(uRes.x / uRes.y, 1.0) / (0.5 * length(vec2(uRes.x / uRes.y, 1.0)));
    float r2 = dot(f, f);
    float cos4 = 1.0 / pow(1.0 + r2 * 0.45, 2.0);
    col *= mix(1.0, cos4, uVignette);
    vec3 s = toSrgb(shoulder(col));
    float n = (hash(gl_FragCoord.xy + uSeed) + hash(gl_FragCoord.yx * 1.37 + uSeed) - 1.0);
    float lum = dot(s, vec3(0.299, 0.587, 0.114));
    s += n * uGrain * 0.09 * (0.35 + lum * (1.0 - lum) * 2.6);
    float ea = edgeAlpha();
    o = vec4(clamp(s, 0.0, 1.0) * ea, ea);   // premultiplied
}
