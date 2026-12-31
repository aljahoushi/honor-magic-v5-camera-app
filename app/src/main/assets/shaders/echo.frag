#version 300 es
precision highp float;
precision highp sampler2D;
precision highp sampler2DArray;
in vec2 uv;
out vec4 o;
// Red is now, green is a moment ago, blue is older. Still things recombine to normal colour.
uniform sampler2D frame;
uniform sampler2DArray hist;
uniform float head, count, gap;
vec3 at(float back) {
    back = min(back, count - 1.0);
    float layers = float(textureSize(hist, 0).z);
    return texture(hist, vec3(uv, mod(head - back + layers, layers))).rgb;
}
void main() {
    o = vec4(texture(frame, uv).r, at(gap).g, at(gap * 2.0).b, 1.0);
}
