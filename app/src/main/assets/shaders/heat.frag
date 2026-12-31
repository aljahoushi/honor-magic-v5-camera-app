#version 300 es
precision highp float;
precision highp sampler2D;
in vec2 uv;
out vec4 o;
// r: heat of recent movement, fading with time.
uniform sampler2D now, bg, state;
uniform float decay, k;
void main() {
    vec3 d = abs(texture(now, uv).rgb - texture(bg, uv).rgb);
    float m = max(d.r, max(d.g, d.b));
    float t = mix(0.10, 0.02, k);
    m = smoothstep(t, t * 3.0, m);
    o = vec4(max(texture(state, uv).r * decay, m), 0.0, 0.0, 1.0);
}
