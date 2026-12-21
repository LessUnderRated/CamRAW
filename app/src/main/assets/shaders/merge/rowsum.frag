// Frames used per pixel, summed along each row of the merged strip (the log's "frames per pixel"); the strip starts at uY0.
uniform highp sampler2D uFused;
uniform int uW;
uniform int uY0;
out vec4 o;
void main() {
    int y = int(gl_FragCoord.y) - uY0; float s = 0.0;
    for (int x = 0; x < uW; ++x) s += texelFetch(uFused, ivec2(x, y), 0).a;
    o = vec4(s, 0.0, 0.0, 1.0);
}
