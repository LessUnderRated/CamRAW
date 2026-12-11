// The reference grey limited to [uC]: how a brighter bracket frame, scaled to the reference (x gain, clipped at gain),
// sees it - both are flat where the brighter frame clipped, so its clipped areas don't pull the alignment off.
uniform sampler2D uSrc;
uniform float uC;
out vec4 o;
void main() { o = vec4(min(texelFetch(uSrc, ivec2(gl_FragCoord.xy), 0).r, uC), 0.0, 0.0, 1.0); }
