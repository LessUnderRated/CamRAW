// Grey of a Bayer frame (BurstAlign.grey, first half): 2x2 sum of black-subtracted samples x 0.25 / (white - black).
uniform highp usampler2DArray uRaw;
uniform int uLayer;
uniform vec4 uBlack;
uniform vec4 uK;               // 0.25 / max(1, white - black) per position
out vec4 o;
void main() {
    ivec2 q = ivec2(gl_FragCoord.xy); ivec2 p = 2 * q;
    float g = (float(texelFetch(uRaw, ivec3(p, uLayer), 0).r) - uBlack.x) * uK.x + (float(texelFetch(uRaw, ivec3(p + ivec2(1, 0), uLayer), 0).r) - uBlack.y) * uK.y +
              (float(texelFetch(uRaw, ivec3(p + ivec2(0, 1), uLayer), 0).r) - uBlack.z) * uK.z + (float(texelFetch(uRaw, ivec3(p + ivec2(1, 1), uLayer), 0).r) - uBlack.w) * uK.w;
    o = vec4(g, 0.0, 0.0, 1.0);
}
