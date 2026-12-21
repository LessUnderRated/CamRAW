// The finished picture at half the size, for a quick look while the exposure is being changed: 2x2 means of the light.
uniform sampler2D uPic;        // extended sRGB
out vec4 o;
void main() {
    ivec2 p = 2 * ivec2(gl_FragCoord.xy); vec3 s = vec3(0.0);
    for (int k = 0; k < 4; ++k) { vec3 c = texelFetch(uPic, p + ivec2(k & 1, k >> 1), 0).rgb; s += vec3(dec(c.r), dec(c.g), dec(c.b)); }
    s *= 0.25;
    o = vec4(encX(s.r), encX(s.g), encX(s.b), 1.0);
}
