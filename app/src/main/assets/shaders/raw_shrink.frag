#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp usampler2D;
in vec2 uv;
layout(location = 0) out vec4 o;
uniform sampler2D src;
void main() {
    vec2 px = 1.0 / vec2(textureSize(src, 0));
    vec2 c = gl_FragCoord.xy * 4.0 * px;
    o = 0.25 * (texture(src, c + px * vec2(-1, -1)) + texture(src, c + px * vec2(1, -1))
              + texture(src, c + px * vec2(-1, 1)) + texture(src, c + px * vec2(1, 1)));
}
