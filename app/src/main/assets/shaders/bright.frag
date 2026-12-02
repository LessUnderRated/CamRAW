#version 300 es
// Bloom source: downsampled energy above white (boosted bokeh highlights) in rgb.
// alpha = "point source" strength: small, near-clipped spots clearly brighter than their surroundings
// (street lights, sun, specular glints). In an 8-bit photo an in-focus light sits at ~1.0, never above,
// so flare/sunstar/streak use this instead of the above-white energy alone.
precision highp float;
uniform sampler2D uSrc;   // bokeh output (linear)
uniform sampler2D uSharp; // prepped input (linear, in focus): light sources flare whatever the focus
uniform vec2 uRes;        // output (small) res
out vec4 o;
float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    vec2 t = 0.25 / uRes;
    vec3 c = 0.25 * (texture(uSrc, uv + vec2(-t.x, -t.y)).rgb + texture(uSrc, uv + vec2(t.x, -t.y)).rgb
                   + texture(uSrc, uv + vec2(-t.x, t.y)).rgb + texture(uSrc, uv + vec2(t.x, t.y)).rgb);
    vec3 sc = 0.25 * (texture(uSharp, uv + vec2(-t.x, -t.y)).rgb + texture(uSharp, uv + vec2(t.x, -t.y)).rgb
                    + texture(uSharp, uv + vec2(-t.x, t.y)).rgb + texture(uSharp, uv + vec2(t.x, t.y)).rgb);
    float l = max(max(sc.r, sc.g), sc.b);
    // surround: two rings (~4 and ~10 small pixels) so both sharp points and defocused highlight discs count
    float r1 = 0.0, r2 = 0.0;
    for (int i = 0; i < 8; i++) {
        float a = float(i) * 0.785398;
        vec2 d = vec2(cos(a), sin(a)) / uRes;
        r1 += luma(texture(uSharp, uv + d * 4.0).rgb);
        r2 += luma(texture(uSharp, uv + d * 10.0).rgb);
    }
    float ring = min(r1, r2) / 8.0;
    float hot = smoothstep(0.85, 1.0, l) * smoothstep(0.25, 0.55, l - ring);
    o = vec4(max(c - 1.0, 0.0) * 0.6, hot);
}
