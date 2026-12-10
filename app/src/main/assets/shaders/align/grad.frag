// Reference gradients (BurstAlign.reference): 5-point central differences, borders clamped. Out (gx, gy).
uniform sampler2D uSrc;
uniform ivec2 uN;
out vec4 o;
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy); int x = p.x, y = p.y;
    float gx = (px(uSrc, uN, x - 2, y) - 8.0 * px(uSrc, uN, x - 1, y) + 8.0 * px(uSrc, uN, x + 1, y) - px(uSrc, uN, x + 2, y)) / 12.0;
    float gy = (px(uSrc, uN, x, y - 2) - 8.0 * px(uSrc, uN, x, y - 1) + 8.0 * px(uSrc, uN, x, y + 1) - px(uSrc, uN, x, y + 2)) / 12.0;
    o = vec4(gx, gy, 0.0, 1.0);
}
