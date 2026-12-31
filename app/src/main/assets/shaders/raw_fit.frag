#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;
in vec2 uv;
layout(location = 0) out vec4 o;
// Guided filter: separates large areas of light from the detail inside them without halos.
uniform sampler2D src;
void main() {
    vec2 m = texture(src, uv).rg;
    float v = max(m.g - m.r * m.r, 0.0), a = v / (v + 0.08);
    o = vec4(a, m.r * (1.0 - a), 0.0, 1.0);
}
