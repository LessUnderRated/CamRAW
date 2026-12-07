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
    // brightest channel: warm / coloured lights clip in one or two channels (sodium, tungsten, LED); large saturated
    // surfaces are kept out by the isolation test below, not by the colour
    float l = max(max(sc.r, sc.g), sc.b);
    // surround: two rings (16 and 40 px at the 1440 px preview; resolution-relative). A light source is brighter
    // than (nearly) every probe - a ring average counted the edges of large blown surfaces, which then threw ghosts, haze and
    // bloom. Ghosts are double reflections off coated surfaces (product of two small reflectances), visible only
    // from sources far above white: small lights, not a sunlit wall that is barely clipped.
    float s = max(uRes.x, uRes.y) / 360.0;
    // Isolation at several ring radii (3 .. 32 quarter-res px at 1440, i.e. 12 .. 128 px: from just outside a small
    // street light to a sun disc ~9% of the frame wide): a light is brighter than (nearly) every probe on SOME ring.
    // 3rd-brightest of 12 probes: a cluster of two or three lights still counts, an edge of a large area does not.
    // A blown wall or window larger than the biggest ring is never isolated.
    float iso = 0.0;
    float lc = luma(sc);
    for (int r = 0; r < 4; r++) {
        float rad = s * 3.0 * pow(2.2, float(r));
        vec3 top = vec3(0.0);
        for (int i = 0; i < 12; i++) {
            float a = float(i) * 0.5236 + 0.26 * float(r);
            float v = luma(texture(uSharp, uv + vec2(cos(a), sin(a)) * rad / uRes).rgb);
            top = v > top.x ? vec3(v, top.xy) : v > top.y ? vec3(top.x, v, top.y) : vec3(top.xy, max(top.z, v));
        }
        iso = max(iso, smoothstep(0.1, 0.3, lc - top.z));
    }
    float hot = smoothstep(0.85, 1.0, l) * iso;
    // rgb: energy above white plus the light's own colour where it is a light (bloom, and the sources' colour)
    o = vec4(max(c - 1.0, 0.0) * 0.6 + hot * sc / max(l, 1e-4), hot);
}
