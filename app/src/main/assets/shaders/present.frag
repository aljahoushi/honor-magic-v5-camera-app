#version 300 es
precision highp float;
precision highp sampler2D;
in vec2 uv;
out vec4 o;
// Left of the split shows the plain camera, right of it the processed picture.
uniform sampler2D frame, result;
uniform float split;
void main() { o = vec4(uv.x < split ? texture(frame, uv).rgb : texture(result, uv).rgb, 1.0); }
