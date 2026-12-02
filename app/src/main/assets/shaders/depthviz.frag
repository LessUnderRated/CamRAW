#version 300 es
// Depth view: the same guided-upsampled depth the renderer uses, as a red (near) -> blue (far) map,
// optionally mixed over the photo.
precision highp float;
uniform sampler2D uImage;
uniform sampler2D uDepth;
uniform sampler2D uGuide;
uniform vec2 uRes;
uniform vec2 uDepthRes;
uniform float uEdge;     // joint-bilateral range weight (EDGE SNAP)
uniform float uSpatial;  // joint-bilateral spatial weight
uniform float uDK;       // metric: D = uDK / texel
uniform float uFocusD;   // meters
uniform float uRange;    // focus range band (fraction of 1/S)
uniform float uFarClip;
uniform float uStride;     // SMOOTH: kernel footprint in depth texels (support grows with SMOOTH)
uniform float uMix;      // 0 photo .. 1 depth
uniform float uLo;       // normalized inverse depth mapped to far end
uniform float uHi;       // ... and to near end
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

vec3 turbo(float x) {
    vec4 v4 = vec4(1.0, x, x * x, x * x * x);
    vec2 v2 = v4.zw * v4.z;
    return clamp(vec3(
        dot(v4, vec4(0.13572138, 4.61539260, -42.66032258, 132.13108234)) + dot(v2, vec2(-152.94239396, 59.28637943)),
        dot(v4, vec4(0.09140261, 2.19418839, 4.84296658, -14.18503333)) + dot(v2, vec2(4.27729857, 2.82956604)),
        dot(v4, vec4(0.10667330, 12.64194608, -60.58204836, 110.36276771)) + dot(v2, vec2(-89.90310912, 27.34824973))), 0.0, 1.0);
}

void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    if (uFlipY > 0.5) uv.y = 1.0 - uv.y;
    vec3 c = texture(uImage, uv).rgb;
    vec2 dp = uv * uDepthRes - 0.5;
    vec2 base = floor(dp);
    float wsum = 0.0, isum = 0.0;
    for (int j = -1; j <= 2; j++) {
        for (int i = -1; i <= 2; i++) {
            vec2 cell = base + (vec2(float(i), float(j)) - 0.5) * uStride + 0.5;
            vec2 tuv = (cell + 0.5) / uDepthRes;
            vec2 dd = cell - dp;
            vec3 dc = texture(uGuide, tuv).rgb - c;
            float w = exp(-dot(dd, dd) * uSpatial) * exp(-dot(dc, dc) * uEdge) + 1e-6;
            wsum += w; isum += w * texture(uDepth, tuv).r;
        }
    }
    float inv = max(isum / wsum, 1e-6);
    // Colour by METRIC distance on a fixed log scale (0.2 m red ... far end blue), so FOCAL CAL and FAR CLIP
    // visibly change the map instead of being normalised away.
    float D = min(uDK / inv, uFarClip);
    float far = min(uFarClip, 60.0);
    float t = 1.0 - clamp(log(D / 0.2) / log(far / 0.2), 0.0, 1.0);    // 1 = near (red), 0 = far (blue)
    vec3 col = turbo(t);
    float dInv = abs(1.0 / uFocusD - 1.0 / D);
    float band = max(uRange / uFocusD, 0.015 / uFocusD);                // show at least a thin focus plane
    col = mix(col, vec3(1.0), 0.85 * (1.0 - smoothstep(band * 0.85, band * 1.15, dInv)));   // in focus = white
    float ea = edgeAlpha();
    o = vec4(mix(c, col, uMix) * ea, ea);
}
