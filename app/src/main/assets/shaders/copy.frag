#version 300 es
precision highp float;
precision highp sampler2D;
in vec2 uv;
out vec4 o;
uniform sampler2D src;
void main() { o = vec4(texture(src, uv).rgb, 1.0); }
