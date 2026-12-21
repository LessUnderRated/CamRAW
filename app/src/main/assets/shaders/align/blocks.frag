// Two pictures over the same coarse blocks (uBs x uBs pixels), for their brightness ratio (BurstAlign.pairGain):
// mean of each, brightest sample of each.
uniform sampler2D uRef;
uniform sampler2D uMov;
uniform int uBs;
out vec4 o;
void main() {
    ivec2 p0 = ivec2(gl_FragCoord.xy) * uBs;
    vec2 s = vec2(0.0), m = vec2(0.0);
    for (int y = 0; y < uBs; ++y) for (int x = 0; x < uBs; ++x) {
        vec2 v = vec2(texelFetch(uRef, p0 + ivec2(x, y), 0).r, texelFetch(uMov, p0 + ivec2(x, y), 0).r);
        s += v; m = max(m, v);
    }
    o = vec4(s / float(uBs * uBs), m);
}
