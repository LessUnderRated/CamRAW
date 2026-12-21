// The finished picture as shown (8-bit look: through the shoulder), averaged over uF x uF pixels: the develop's side of the
// phone look (PhoneLook.boxDown). Alpha: its luma, as PhoneLook.lum.
uniform sampler2D uPic;        // extended sRGB
uniform int uF;
uniform float uWT;
out vec4 o;
void main() {
    ivec2 p = uF * ivec2(gl_FragCoord.xy); vec3 s = vec3(0.0);
    for (int y = 0; y < uF; ++y) for (int x = 0; x < uF; ++x) s += sdr(texelFetch(uPic, p + ivec2(x, y), 0).rgb, uWT);
    s /= float(uF * uF);
    o = vec4(s, dot(s, vec3(0.2126, 0.7152, 0.0722)));
}
