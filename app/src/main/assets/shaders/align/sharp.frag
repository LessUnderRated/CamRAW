// Sharpness for picking the reference (BurstAlign.sharpness): per row, the sum of squared forward differences.
uniform sampler2D uSrc;
uniform ivec2 uN;
out vec4 o;
void main() {
    int y = int(gl_FragCoord.y);
    float r = 0.0;
    if (y < uN.y - 1) for (int x = 0; x < uN.x - 1; ++x) {
        float c = texelFetch(uSrc, ivec2(x, y), 0).r;
        float dx = texelFetch(uSrc, ivec2(x + 1, y), 0).r - c, dy = texelFetch(uSrc, ivec2(x, y + 1), 0).r - c;
        r += dx * dx + dy * dy;
    }
    o = vec4(r, 0.0, 0.0, 1.0);
}
