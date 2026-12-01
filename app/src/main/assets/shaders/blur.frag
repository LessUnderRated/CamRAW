#version 300 es
// Separable Gaussian (sigma ~ 4 texels) for bloom.
precision highp float;
uniform sampler2D uSrc;
uniform vec2 uRes;
uniform vec2 uDir;
out vec4 o;
void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    vec3 acc = vec3(0.0); float ws = 0.0;
    for (int k = -12; k <= 12; k++) {
        float w = exp(-float(k * k) / 32.0);
        acc += w * texture(uSrc, uv + uDir * float(k) / uRes).rgb;
        ws += w;
    }
    o = vec4(acc / ws, 1.0);
}
