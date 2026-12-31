#version 300 es
precision highp float;
precision highp sampler2D;
in vec2 uv;
out vec4 o;
// What changed at the frequencies we care about, and nothing else.
uniform sampler2D fast, slow;
void main() { o = vec4(texture(fast, uv).rgb - texture(slow, uv).rgb, 1.0); }
