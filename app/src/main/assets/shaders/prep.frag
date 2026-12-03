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
uniform float uEdge;        // joint-bilateral range weight (EDGE SNAP), default 80
uniform float uSpatial;     // joint-bilateral spatial weight (1/SMOOTH^2), default 0.7
uniform float uFarClip;
uniform float uStride;     // SMOOTH: kernel footprint in depth texels (support grows with SMOOTH)     // meters; distances beyond are clipped (sky)
uniform float uRange;       // FOCUS RANGE: half-width of the sharp zone, as a fraction of 1/S
uniform float uFieldSoft;   // px of blur at the frame corner for in-focus subjects (coma/field curvature)
uniform float uDiffPx;      // diffraction blur radius px (Airy, grows with f-number)
out vec4 o;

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

    vec3 lin = toLin(c) * exp2(uExposure);
    float m = max(max(c.r, c.g), c.b);
    // Re-expand clipped highlights ONLY where they will be defocused (bokeh energy). In-focus
    // glints keep their original value, so sharp areas never glow or sparkle.
    float defocus = smoothstep(1.5, 8.0, abs(coc));
    // Only real lights (a near-clipped spot clearly brighter than its surround), not whole blown walls/windows:
    // the old gate boosted every clipped area, which washed out bright scenes.
    float boost = uHighlights * defocus * pow(smoothstep(0.88, 1.0, m), 3.0);
    if (boost > 0.0) {
        // surround probed at a fixed fraction of the frame (10 px at the 1440 px preview), so export matches preview
        vec2 rr = 10.0 * max(uRes.x, uRes.y) / 1440.0 / uRes;
        float ring = 0.0;
        for (int i = 0; i < 8; i++) {
            float a = float(i) * 0.785398;
            ring += dot(texture(uImage, uv + vec2(cos(a), sin(a)) * rr).rgb, vec3(0.2126, 0.7152, 0.0722));
        }
        float isolated = smoothstep(0.12, 0.35, dot(c, vec3(0.2126, 0.7152, 0.0722)) - ring / 8.0);
        lin *= 1.0 + 12.0 * boost * isolated;
    }
    o = vec4(lin, coc);
}
