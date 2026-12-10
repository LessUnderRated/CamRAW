// Local tone-map gain per quad: fused grey (linear again) over the long exposure's, clamped (RawDevelop.localToneMap).
uniform sampler2D uFused;      // collapsed level 0, .r
uniform sampler2D uLevel0;     // (e1, e2, ws, grey)
uniform float uGl;
uniform float uRatio;
#define LTM_MAX_UP 1.5
out vec4 o;
void main() {
    ivec2 q = ivec2(gl_FragCoord.xy);
    float grey = texelFetch(uLevel0, q, 0).w; float lg = grey * uGl;
    float g = lg < 1e-5 ? 1.0 : clamp(dec(clamp(texelFetch(uFused, q, 0).r, 0.0, 1.0)) / lg, 1.0 / uRatio, LTM_MAX_UP);
    o = vec4(g, grey, 0.0, 1.0);
}
