// The reference's statistics through the same biquadratic filter the moving frames are warped with.
uniform sampler2D uStats;
out vec4 o;
void main() { o = warpStats(uStats, gl_FragCoord.xy / vec2(textureSize(uStats, 0))); }
