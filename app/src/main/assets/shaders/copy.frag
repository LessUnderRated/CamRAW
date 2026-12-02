#version 300 es
// Plain resample of a 2D texture (ring frame -> small depth-input frame, or passthrough to the screen).
precision highp float;
uniform sampler2D uSrc;
uniform vec2 uRes;
uniform float uFlipY;   // 1 when drawing to the window (GL origin bottom-left)
out vec4 o;

// Soft transparent edges when drawing to the camera screen (window origin is bottom-left).
uniform vec2 uFade;      // (bottom, top) fade heights as a fraction of the view; 0 = none
float edgeAlpha() {
    float y = gl_FragCoord.y / uRes.y;
    float a = 1.0;
    if (uFade.x > 0.0) a *= smoothstep(0.0, uFade.x, y);
    if (uFade.y > 0.0) a *= smoothstep(0.0, uFade.y, 1.0 - y);
    return a;
}
void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    if (uFlipY > 0.5) uv.y = 1.0 - uv.y;
    float ea = edgeAlpha();
    o = vec4(texture(uSrc, uv).rgb * ea, ea);
}
