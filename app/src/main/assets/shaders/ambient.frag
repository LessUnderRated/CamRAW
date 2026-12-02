#version 300 es
// Ambient colour field (YouTube "ambient mode" style): the viewfinder reduced to a tiny image of its
// dominant colours, smoothed over time against the previous field so it drifts instead of flickering.
precision highp float;
uniform sampler2D uView;   // rendered viewfinder (mipmapped)
uniform sampler2D uPrev;   // previous ambient field
uniform vec2 uRes;         // ambient field size (e.g. 16x24)
uniform float uLod;        // mip level matching the field size
uniform float uMix;        // temporal blend (0..1, ~0.12)
out vec4 o;
void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    vec3 now = textureLod(uView, uv, uLod).rgb;
    vec3 prev = texture(uPrev, uv).rgb;
    o = vec4(mix(prev, now, uMix), 1.0);
}
