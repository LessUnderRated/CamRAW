// Per-tile Gauss-Newton Hessian of the reference (BurstAlign.reference): sums of gx^2, gx gy, gy^2 over uTs x uTs.
uniform sampler2D uGrad;
uniform int uTs;
out vec4 o;
void main() {
    ivec2 t = ivec2(gl_FragCoord.xy);
    float xx = 0.0, xy = 0.0, yy = 0.0;
    for (int y = 0; y < uTs; ++y) for (int x = 0; x < uTs; ++x) {
        vec2 g = texelFetch(uGrad, t * uTs + ivec2(x, y), 0).rg;
        xx += g.x * g.x; xy += g.x * g.y; yy += g.y * g.y;
    }
    o = vec4(xx, xy, yy, 1.0);
}
