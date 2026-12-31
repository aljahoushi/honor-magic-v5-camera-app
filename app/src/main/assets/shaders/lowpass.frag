#version 300 es
precision highp float;
precision highp sampler2D;
in vec2 uv;
out vec4 o;
uniform sampler2D src, state;
uniform float a;
void main() { o = vec4(mix(texture(state, uv).rgb, texture(src, uv).rgb, a), 1.0); }
