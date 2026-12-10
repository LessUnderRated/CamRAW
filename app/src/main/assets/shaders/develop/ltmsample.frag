// The median correction's sample grid (RawDevelop.ltmSampleGrid): (grey, gain) at every uSt-th quad from uOrg.
uniform sampler2D uGain;       // (gain, grey)
uniform ivec2 uOrg;
uniform int uSt;
out vec4 o;
void main() { o = texelFetch(uGain, uOrg + ivec2(gl_FragCoord.xy) * uSt, 0); }
