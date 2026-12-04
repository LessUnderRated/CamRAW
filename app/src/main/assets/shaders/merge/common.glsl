// Shared by the burst merge shaders (prepended after "#version 300 es"). Handheld multi-frame merge after
// Wronski et al. 2019 / Lafenetre, Facciolo & Eboli (IPOL 2023), github.com/Jamy-L/Handheld-Multi-Frame-Super-Resolution.
precision highp float;
precision highp int;
precision highp usampler2DArray;
precision highp sampler2DArray;

uniform highp usampler2DArray uRaw;   // the burst, one layer per frame (16-bit sensor values)
uniform vec4 uBlack;                  // black level per quad position (y&1)*2 + (x&1)
uniform float uWhite;
uniform ivec4 uCh;                    // colour at each quad position: 0 R, 1 G, 2 B
uniform ivec2 uOffR, uOffG1, uOffG2, uOffB;   // where R, G1, G2, B sit in a quad
uniform ivec2 uRawSize;               // raw pixels
uniform ivec2 uQuadSize;              // quads = grey pixels

float rawAt(ivec2 p, int layer) {
    uint v = texelFetch(uRaw, ivec3(p, layer), 0).r;
    int q = (p.y & 1) * 2 + (p.x & 1);
    return (float(v) - uBlack[q]) / (uWhite - uBlack[q]);
}

// The local statistics of a moving frame, warped to a sub-pixel position: their biquadratic filter
// (GPU Gems 2 ch. 20, four bilinear taps). uv in 0..1 of the stats texture.
vec4 warpStats(sampler2D t, vec2 uv) {
    vec2 ts = vec2(textureSize(t, 0));
    vec2 texel = 1.0 / ts;
    vec2 pos = uv * ts - 0.5;
    vec2 base = floor(pos + 0.5);
    vec2 f = pos - base;
    vec2 lw = 0.5 * (0.5 - f) * (0.5 - f);
    vec2 hw = 0.5 * (0.5 + f) * (0.5 + f);
    vec2 lo = (base + 0.5 - lw / (1.0 - hw)) * texel;
    vec2 hi = (base + 1.5) * texel;
    vec4 top = mix(texture(t, lo), texture(t, vec2(hi.x, lo.y)), hw.x);
    vec4 bot = mix(texture(t, vec2(lo.x, hi.y)), texture(t, hi), hw.x);
    return mix(top, bot, hw.y);
}

// Noise table (BurstAlign.noiseLut): rows of uNoiseN points over sqrt-domain brightness 0..1, linear in between.
uniform highp sampler2D uNoise;
uniform int uNoiseN;
vec4 noiseAt(float u, int row) {
    float x = clamp(u, 0.0, 1.0) * float(uNoiseN - 1);
    int i = min(int(floor(x)), uNoiseN - 2);
    return mix(texelFetch(uNoise, ivec2(i, row), 0), texelFetch(uNoise, ivec2(i + 1, row), 0), x - float(i));
}

// Per-tile flow (BurstAlign.flowTexture): 16x16 grey-pixel tiles every 8, nearest tile centre (point sampling).
uniform highp sampler2DArray uFlow;
uniform ivec2 uFlowN;
vec4 flowAt(vec2 grey, int layer) {
    ivec2 i = clamp(ivec2(floor((grey - 4.0) / 8.0)), ivec2(0), uFlowN - 1);
    return texelFetch(uFlow, ivec3(i, layer), 0);
}
