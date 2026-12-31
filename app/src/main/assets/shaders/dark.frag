#version 300 es
precision highp float;
precision highp sampler2D;
in vec2 uv;
out vec4 o;
uniform sampler2D stack;
uniform float gain;
void main() {
    vec3 l = max(texture(stack, uv).rgb - 0.0004, 0.0) * gain;
    float y = dot(l, vec3(0.2126, 0.7152, 0.0722));
    l *= (1.0 + y / 4.0) / (1.0 + y); // roll highlights off instead of clipping
    o = vec4(pow(clamp(l, 0.0, 1.0), vec3(1.0 / 2.2)), 1.0);
}
