#version 300 es
precision highp float;
precision highp sampler2D;
in vec2 uv;
out vec4 o;
// Decorrelation stretch: pulls apart colours that are almost identical.
uniform sampler2D frame;
uniform mat3 M;
uniform vec3 mean;
uniform float k;
void main() {
    vec3 f = texture(frame, uv).rgb;
    vec3 s = M * (f - mean) + 0.5;
    o = vec4(clamp(mix(f, s, k), 0.0, 1.0), 1.0);
}
