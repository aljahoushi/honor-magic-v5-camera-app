#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;
in vec2 uv;
layout(location = 0) out vec4 o;
uniform sampler2D src;
uniform vec2 dir;
void main() {
    vec4 s = vec4(0.0);
    for (int i = -14; i <= 14; i++) s += texture(src, uv + dir * float(i));
    o = s / 29.0;
}
