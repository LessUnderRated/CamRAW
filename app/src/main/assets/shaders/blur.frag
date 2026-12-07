#version 300 es
// Separable Gaussian (sigma ~ 4 texels) for bloom.
precision highp float;
uniform sampler2D uSrc;
uniform vec2 uRes;
uniform vec2 uDir;
uniform float uLod;   // mip of the source to read (the source is larger than this buffer)
out vec4 o;
void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    vec4 acc = vec4(0.0); float ws = 0.0;
    for (int k = -12; k <= 12; k++) {
        float w = exp(-float(k * k) / 32.0);
        acc += w * textureLod(uSrc, uv + uDir * float(k) / uRes, uLod);
        ws += w;
    }
    o = acc / ws;   // alpha (point sources) is blurred too: soft ghosts
}
