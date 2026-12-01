#version 300 es
// Bloom source: downsampled energy above a threshold.
precision highp float;
uniform sampler2D uSrc;   // bokeh output (linear)
uniform vec2 uRes;        // output (small) res
out vec4 o;
void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    vec2 t = 0.25 / uRes;
    vec3 c = 0.25 * (texture(uSrc, uv + vec2(-t.x, -t.y)).rgb + texture(uSrc, uv + vec2(t.x, -t.y)).rgb
                   + texture(uSrc, uv + vec2(-t.x, t.y)).rgb + texture(uSrc, uv + vec2(t.x, t.y)).rgb);
    o = vec4(max(c - 1.0, 0.0) * 0.6, 1.0);   // only energy above white (boosted bokeh highlights)
}
