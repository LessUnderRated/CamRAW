// 5x5 minimum of the robustness (their min5x5): a rejected spot stays rejected around its edges.
uniform sampler2D uSrc;
out vec4 o;
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy); ivec2 mx = textureSize(uSrc, 0) - 1;
    float m = 1.0;
    for (int y = -2; y <= 2; ++y) for (int x = -2; x <= 2; ++x) m = min(m, texelFetch(uSrc, clamp(p + ivec2(x, y), ivec2(0), mx), 0).r);
    o = vec4(m);
}
