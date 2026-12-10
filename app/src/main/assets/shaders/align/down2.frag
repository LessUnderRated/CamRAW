// One octave (BurstAlign.down2): [1,2,1] / 4 at the even positions, both axes, borders clamped; odd sizes round up.
uniform sampler2D uSrc;
uniform ivec2 uN;
out vec4 o;
void main() {
    ivec2 x = ivec2(gl_FragCoord.xy);
    float t[3];
    for (int j = -1; j <= 1; ++j) { int y = clamp(2 * x.y + j, 0, uN.y - 1);
        t[j + 1] = 0.25 * (px(uSrc, uN, 2 * x.x - 1, y) + 2.0 * px(uSrc, uN, 2 * x.x, y) + px(uSrc, uN, 2 * x.x + 1, y)); }
    o = vec4(0.25 * (t[0] + 2.0 * t[1] + t[2]), 0.0, 0.0, 1.0);
}
