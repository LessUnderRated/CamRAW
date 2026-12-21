#version 300 es
// Separable Gaussian, sigma = 4 * uStep texels (uStep unset = 1): bloom, ghosts and the lens glow on the fixed-size soft buffers.
precision highp float;
uniform mediump sampler2D uSrc;   // colours in half precision, as they are stored: twice the arithmetic per clock on Adreno
uniform vec2 uRes;
uniform vec2 uDir;
uniform float uLod;   // mip of the source to read (the source is larger than this buffer)
uniform float uStep;  // tap spacing in texels: wider Gaussians at the same cost
out vec4 o;
void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    mediump vec4 acc = vec4(0.0); mediump float ws = 0.0; float st = uStep > 0.0 ? uStep : 1.0;
    for (int k = -12; k <= 12; k++) {
        mediump float w = exp(-float(k * k) / 32.0);
        acc += w * textureLod(uSrc, uv + uDir * float(k) * st / uRes, uLod);
        ws += w;
    }
    o = acc / ws;   // alpha (point sources) is blurred too: soft ghosts
}
