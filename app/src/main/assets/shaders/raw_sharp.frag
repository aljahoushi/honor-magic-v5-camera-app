#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp usampler2D;
in vec2 uv;
layout(location = 0) out vec4 o;
// How crisp each region is; the crispest frame of a burst becomes the reference.
uniform sampler2D src;
uniform vec2 cells;
void main() {
    vec2 size = vec2(textureSize(src, 0));
    vec2 cell = size / cells, at = floor(gl_FragCoord.xy) * cell;
    float s = 0.0;
    for (int y = 0; y < 8; y++) for (int x = 0; x < 8; x++) {
        ivec2 p = ivec2(at + cell * (vec2(x, y) + 0.5) / 8.0);
        float a = texelFetch(src, p, 0).a;
        s += abs(a - texelFetch(src, min(p + ivec2(2, 0), ivec2(size) - 1), 0).a) + abs(a - texelFetch(src, min(p + ivec2(0, 2), ivec2(size) - 1), 0).a);
    }
    o = vec4(s / 64.0);
}
