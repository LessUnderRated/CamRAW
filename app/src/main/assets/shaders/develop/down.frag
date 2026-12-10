// Gaussian pyramid step (RawDevelop.down), one direction: 5-tap binomial (1 4 6 4 1) / 16 at every second sample,
// borders clamped. uDir (1, 0): columns halved (src uSrcN, out ((w + 1) / 2) x h); (0, 1): rows.
uniform sampler2D uSrc;
uniform ivec2 uSrcN;
uniform ivec2 uDir;
out vec4 o;
vec4 at(ivec2 p) { return texelFetch(uSrc, clamp(p, ivec2(0), uSrcN - 1), 0); }
void main() {
    ivec2 x = ivec2(gl_FragCoord.xy);
    ivec2 c = x * (ivec2(1) + uDir);
    o = (at(c - 2 * uDir) + 4.0 * at(c - uDir) + 6.0 * at(c) + 4.0 * at(c + uDir) + at(c + 2 * uDir)) / 16.0;
}
