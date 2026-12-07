#version 300 es
// Frame statistics for HAZE / HOOD / FILTER, once per render into a 1x1 target: the mean luminance of the whole frame and
// of its border (outer ~7%: what the scene just outside the frame is like). Read from the frame blurred on the fixed
// 360 px soft buffer (sigma 2.5% of the frame), so preview, export and infograph crops all get the same numbers - the
// top of a mip chain is not the mean for sizes that are not powers of two (each halving drops a row or column).
precision highp float;
uniform sampler2D uSrc;
out vec4 o;
float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
void main() {
    float m = 0.0, b = 0.0, nb = 0.0;
    for (int j = 0; j < 24; j++) for (int i = 0; i < 32; i++) {
        float y = luma(textureLod(uSrc, (vec2(float(i), float(j)) + 0.5) / vec2(32.0, 24.0), 0.0).rgb);
        m += y;
        if (i < 2 || i > 29 || j < 2 || j > 21) { b += y; nb += 1.0; }
    }
    o = vec4(m / 768.0, b / nb, 0.0, 1.0);
}
