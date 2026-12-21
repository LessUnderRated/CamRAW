// RAW DEVELOP on the GPU (GpuDevelop.kt; tools/harness/develop.html runs the same passes in WebGL2 for validation
// against the CPU develop, RawDevelop.develop, which these passes reproduce step by step).
// Textures: uRaw = raw sensor values (R16UI, w x h). "Quad" textures are RGBA32F at (w/2) x (h/2): one texel per 2x2
// Bayer quad, channel p = the sample at (2qx + (p & 1), 2qy + (p >> 1)); uPat gives each p's colour (0 R, 1 G, 2 B).
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp usampler2D;
precision highp usampler2DArray;

uniform highp usampler2D uRaw;
uniform vec4 uBlack;          // per p
uniform vec4 uScale;          // per p: 1 / (white - black)
uniform ivec4 uPat;           // colour per p
uniform ivec2 uSize;          // w, h
uniform ivec2 uQ;             // qw, qh
uniform sampler2D uGains;     // WB x shading per 8x8-pixel block (RGB32F, uGB)
uniform ivec2 uGB;

#define CLIP_LO 0.92
#define CLIP_HI 0.98
#define FADE_FIRST 0.75
#define FADE_SECOND 0.6

int patOf(int p) { return p == 0 ? uPat.x : p == 1 ? uPat.y : p == 2 ? uPat.z : uPat.w; }
float comp(vec4 v, int p) { return p == 0 ? v.x : p == 1 ? v.y : p == 2 ? v.z : v.w; }
float comp3(vec3 v, int c) { return c == 0 ? v.x : c == 1 ? v.y : v.z; }
int phase(ivec2 px) { return ((px.y & 1) << 1) | (px.x & 1); }
ivec2 siteOf(int p) { return ivec2(p & 1, p >> 1); }
int pOfColour(int c) { return uPat.x == c ? 0 : uPat.y == c ? 1 : uPat.z == c ? 2 : 3; }
int lastPOfColour(int c) { return uPat.w == c ? 3 : uPat.z == c ? 2 : uPat.y == c ? 1 : 0; }

float rawAt(ivec2 px) { return float(texelFetch(uRaw, px, 0).r); }
/** share of the sensor range (black 0, white 1), not clamped */
float share(ivec2 px) { int p = phase(px); return (rawAt(px) - comp(uBlack, p)) * comp(uScale, p); }
vec3 gainsAtBlock(ivec2 b) { return texelFetch(uGains, clamp(b, ivec2(0), uGB - 1), 0).rgb; }
vec3 gainsAtPx(ivec2 px) { return gainsAtBlock(px >> 3); }
/** a full-resolution value from a quad texture */
float quadAt(sampler2D t, ivec2 px) { return comp(texelFetch(t, px >> 1, 0), phase(px)); }

float enc(float l) { float v = clamp(l, 0.0, 1.0); return v <= 0.0031308 ? v * 12.92 : 1.055 * pow(v, 1.0 / 2.4) - 0.055; }
float encX(float l) { float v = max(l, 0.0); return v <= 0.0031308 ? v * 12.92 : 1.055 * pow(v, 1.0 / 2.4) - 0.055; }
float dec(float c) { return c <= 0.04045 ? c / 12.92 : pow((c + 0.055) / 1.055, 2.4); }

#define SHOULDER 0.5
/** The hue-preserving shoulder: linear colours above SHOULDER brought under 1 (wT: its white parameter). */
vec3 shoulder(vec3 c, float wT) {
    float mx = max(c.r, max(c.g, c.b));
    if (mx <= SHOULDER) return c;
    float t = (mx - SHOULDER) / (1.0 - SHOULDER);
    return c * ((t >= wT ? 1.0 : SHOULDER + (1.0 - SHOULDER) * t * (1.0 + t / (wT * wT)) / (1.0 + t)) / mx);
}
/** The finished picture (extended sRGB, highlights above white kept) as the 8-bit develop shows it. */
vec3 sdr(vec3 e, float wT) { vec3 c = shoulder(vec3(dec(e.r), dec(e.g), dec(e.b)), wT); return vec3(enc(c.r), enc(c.g), enc(c.b)); }
