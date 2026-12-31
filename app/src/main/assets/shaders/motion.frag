#version 300 es
precision highp float;
precision highp sampler2D;
in vec2 uv;
out vec4 o;
uniform sampler2D frame, heat;
void main() {
    vec3 f = texture(frame, uv).rgb;
    float h = texture(heat, uv).r;
    float y = dot(f, vec3(0.299, 0.587, 0.114));
    vec3 still = vec3(0.55, 0.65, 0.80) * y * 0.16;
    vec3 ember = mix(vec3(0.35, 0.05, 0.20), vec3(1.0, 0.55, 0.05), smoothstep(0.05, 0.7, h));
    vec3 trail = still + ember * h * (0.35 + 0.65 * y);
    o = vec4(mix(trail, f * 1.1, smoothstep(0.75, 1.0, h)), 1.0);
}
