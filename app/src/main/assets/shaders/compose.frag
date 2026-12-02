#version 300 es
// Camera screen compositor. Inside its rect: the sharp viewfinder. Everywhere else: an ambient glow made
// of the frame's dominant colours (tiny colour field stretched over the whole screen, blurred, low opacity
// over black), as in YouTube's ambient mode. Only colour carries over, never recognisable image content.
precision highp float;
uniform sampler2D uView;     // viewfinder (row 0 = top)
uniform sampler2D uAmb;      // ambient colour field (row 0 = top)
uniform vec2 uRes;           // window px
uniform vec4 uRect;          // viewfinder rect: x, top, w, h (px, top-left origin)
uniform float uOpacity;      // glow strength over black
out vec4 o;

vec2 mirror(vec2 uv) { return 1.0 - abs(1.0 - abs(uv)); }   // reflect across 0 and 1 (valid to |uv| <= 2)

// Image continuation: the frame mirrored across its edge, ring-blurred with a widening mip footprint.
vec3 mirrored(vec2 uv, float out01) {
    float lod = mix(4.5, 7.0, out01);
    vec2 r = exp2(lod) * 1.5 / uRect.zw;
    vec2 c = mirror(clamp(uv, -1.0, 2.0));
    vec3 acc = textureLod(uView, c, lod).rgb * 2.0;
    for (int i = 0; i < 12; i++) {
        float a = float(i) * 0.5235988;
        acc += textureLod(uView, mirror(clamp(uv + r * vec2(cos(a), sin(a)), -1.0, 2.0)), lod).rgb;
    }
    return acc / 14.0;
}

void main() {
    vec2 p = vec2(gl_FragCoord.x, uRes.y - gl_FragCoord.y);
    // Colour field aligned with the viewfinder (as the ambient canvas sits behind the video); outside the
    // frame it continues the colours along the nearest edge instead of pulling them from mid-frame.
    vec2 suv = clamp((p - uRect.xy) / uRect.zw, 0.0, 1.0);
    vec2 r = vec2(0.09, 0.06);                             // extra blur on top of bilinear upscaling
    vec3 amb = texture(uAmb, suv).rgb * 2.0;
    for (int i = 0; i < 8; i++) {
        float a = float(i) * 0.7853982;
        amb += texture(uAmb, suv + r * vec2(cos(a), sin(a))).rgb;
    }
    vec3 glow = amb / 10.0;
    float lum = dot(glow, vec3(0.299, 0.587, 0.114));
    glow = max(mix(vec3(lum), glow, 1.3), 0.0);            // saturation boost (blur averages colours toward grey)
    float below = clamp((p.y - (uRect.y + uRect.w)) / max(uRes.y - (uRect.y + uRect.w), 1.0), 0.0, 1.0);
    glow *= uOpacity * mix(1.0, 0.82, below);              // gentle darkening toward the bottom only
    vec2 uv = (p - uRect.xy) / uRect.zw;
    // distance to the top/bottom edge only (the viewfinder spans the full width); outside horizontally = glow
    float e = min(uv.y, 1.0 - uv.y) * uRect.w;
    if (uv.x < 0.0 || uv.x > 1.0) e = -1.0;
    // Hybrid: in brighter scenes the area next to the frame continues the image itself (mirrored + blurred),
    // dissolving into the colour glow further away; in dark scenes (where that looks muddy) only the glow.
    vec3 mean = textureLod(uView, vec2(0.5), 12.0).rgb;
    float bright = smoothstep(0.16, 0.36, dot(mean, vec3(0.299, 0.587, 0.114)));
    if (false) {   // image continuation disabled: it created a second gradient under the frame's own fade
        // short band only: the image continuation is gone ~10% of the viewfinder height below the frame
        float out01 = clamp(-e / (0.10 * uRect.w), 0.0, 1.0);
        vec3 img = mirrored(uv, out01) * mix(0.92, 0.8, out01);
        glow = mix(glow, img, bright * (1.0 - smoothstep(0.0, 1.0, out01)));
    }
    vec2 cuv = clamp(uv, 0.0, 1.0);
    if (e < 0.0) { o = vec4(glow, 1.0); return; }
    // Bottom edge: tall progressive transition (image softens via mip blur, then melts into the glow).
    // Top edge: short soft fade.
    float eb = (1.0 - uv.y) * uRect.w, et = uv.y * uRect.w;
    float kb = 1.0 - smoothstep(0.0, 0.12 * uRect.w, eb);
    float kt = 1.0 - smoothstep(0.0, 0.025 * uRect.w, et);
    vec3 view = textureLod(uView, cuv, kb * 5.0).rgb;
    float k = max(kb * kb * (3.0 - 2.0 * kb), kt);
    o = vec4(mix(view, glow, k), 1.0);
}
