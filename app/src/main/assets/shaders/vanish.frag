#version 300 es
precision highp float;
precision highp sampler2D;
in vec2 uv;
out vec4 o;
// Running per-pixel median: a value that is only there briefly can never win.
uniform sampler2D frame, state;
uniform float n, stepSize;
void main() {
    vec3 f = texture(frame, uv).rgb, b = texture(state, uv).rgb;
    vec3 d = f - b;
    o = vec4(n < 12.0 ? b + d / (n + 1.0) : b + clamp(d, -stepSize, stepSize), 1.0);
}
