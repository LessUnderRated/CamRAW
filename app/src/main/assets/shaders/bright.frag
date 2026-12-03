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
    // mean of the top two channels: saturated colours (one channel at 1) aren't lights
    float l = 0.5 * (max(max(sc.r, sc.g), sc.b) + max(min(sc.r, sc.g), min(max(sc.r, sc.g), sc.b)));
    // surround: two rings (16 and 40 px at the 1440 px preview; resolution-relative). A light source is brighter
    // than (nearly) every probe - a ring average counted the edges of large blown surfaces, which then threw ghosts, haze and
    // bloom. Ghosts are double reflections off coated surfaces (product of two small reflectances), visible only
    // from sources far above white: small lights, not a sunlit wall that is barely clipped.
    float s = max(uRes.x, uRes.y) / 360.0;
    // 3rd-brightest of 16 probes: a cluster of two or three lights still counts, an edge of a large area does not
    vec3 top = vec3(0.0);
    for (int i = 0; i < 16; i++) {
        float a = float(i / 2) * 0.785398 + 0.39;
        vec2 d = vec2(cos(a), sin(a)) * s / uRes * (i % 2 == 0 ? 4.0 : 10.0);
        float v = luma(texture(uSharp, uv + d).rgb);
        top = v > top.x ? vec3(v, top.xy) : v > top.y ? vec3(top.x, v, top.y) : vec3(top.xy, max(top.z, v));
    }
    float ring = top.z;
    float hot = smoothstep(0.85, 1.0, l) * smoothstep(0.1, 0.3, l - ring);
    o = vec4(max(c - 1.0, 0.0) * 0.6, hot);
}
