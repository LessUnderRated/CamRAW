// The rows of nccrow added up: one texel per candidate.
uniform sampler2D uS0;
uniform sampler2D uS1;
layout(location = 0) out vec4 o0;
layout(location = 1) out vec4 o1;
void main() {
    int k = int(gl_FragCoord.x); vec4 a = vec4(0.0), b = vec4(0.0);
    for (int y = 0; y < uG.y; ++y) { a += texelFetch(uS0, ivec2(k, y), 0); b += texelFetch(uS1, ivec2(k, y), 0); }
    o0 = a; o1 = b;
}
