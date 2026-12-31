#version 300 es
precision highp float;
precision highp sampler2D;
in vec2 uv;
out vec4 o;
// 4x4 box reduction in float, so sub-8-bit brightness changes survive the averaging.
uniform sampler2D src;
uniform vec2 px;
void main() {
    o = vec4((texture(src, uv + px * vec2(-1.0, -1.0)).rgb + texture(src, uv + px * vec2(1.0, -1.0)).rgb
            + texture(src, uv + px * vec2(-1.0, 1.0)).rgb + texture(src, uv + px * vec2(1.0, 1.0)).rgb) * 0.25, 1.0);
}
