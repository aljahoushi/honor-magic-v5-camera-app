#version 300 es
precision highp float;
precision highp sampler2D;
in vec2 uv;
out vec4 o;
// Two-cone (deuteranope-like) colour, as in dogs, plus their softer eyesight.
uniform sampler2D frame;
uniform vec2 px;
uniform float k;
void main() {
    vec3 c = vec3(0.0); float w = 0.0;
    float r = k * 7.0;
    for (int y = -3; y <= 3; y++) for (int x = -3; x <= 3; x++) {
        float g = exp(-float(x * x + y * y) / 5.0);
        c += g * pow(texture(frame, uv + px * vec2(x, y) * r / 3.0).rgb, vec3(2.2)); w += g;
    }
    c /= w;
    c = vec3(dot(c, vec3(0.29275, 0.70725, 0.0)), dot(c, vec3(0.29275, 0.70725, 0.0)), dot(c, vec3(-0.02234, 0.02234, 1.0)));
    o = vec4(pow(clamp(c, 0.0, 1.0), vec3(1.0 / 2.2)), 1.0);
}
