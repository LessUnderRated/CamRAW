#version 300 es
// Plain resample of a 2D texture (ring frame -> small depth-input frame, or passthrough to the screen).
precision highp float;
uniform sampler2D uSrc;
uniform vec2 uRes;
uniform float uFlipY;   // 1 when drawing to the window (GL origin bottom-left)
out vec4 o;
void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    if (uFlipY > 0.5) uv.y = 1.0 - uv.y;
    o = vec4(texture(uSrc, uv).rgb, 1.0);
}
