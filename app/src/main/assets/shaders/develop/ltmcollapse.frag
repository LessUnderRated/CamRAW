// Exposure fusion collapse, one level (RawDevelop.localToneMap): this level's blended Laplacian detail on top of the
// coarser result (uPrev, R in .r). uFine / uCoarse: pyramid levels (e1, e2, ws) at this size and the next coarser.
// uPrev unset (uTop = 1): the coarsest level, blended as it is.
uniform sampler2D uFine;
uniform sampler2D uCoarse;
uniform sampler2D uPrev;
uniform ivec2 uCoarseN;
uniform int uTop;
out vec4 o;
vec4 upAt(sampler2D s, ivec2 x) {
    vec2 f = clamp((vec2(x) + 0.5) * 0.5 - 0.5, vec2(0.0), vec2(uCoarseN) - 1.0);
    ivec2 a = min(ivec2(f), uCoarseN - 1); ivec2 b = min(a + 1, uCoarseN - 1); vec2 t = f - vec2(a);
    return mix(mix(texelFetch(s, a, 0), texelFetch(s, ivec2(b.x, a.y), 0), t.x), mix(texelFetch(s, ivec2(a.x, b.y), 0), texelFetch(s, b, 0), t.x), t.y);
}
void main() {
    ivec2 x = ivec2(gl_FragCoord.xy);
    vec4 f = texelFetch(uFine, x, 0);
    if (uTop == 1) { o = vec4(f.z * f.x + (1.0 - f.z) * f.y, 0.0, 0.0, 1.0); return; }
    vec4 c = upAt(uCoarse, x);
    float d1 = f.x - c.x, d2 = f.y - c.y;
    o = vec4(upAt(uPrev, x).r + f.z * d1 + (1.0 - f.z) * d2, 0.0, 0.0, 1.0);
}
