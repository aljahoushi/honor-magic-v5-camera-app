#version 300 es
precision highp float;
precision highp sampler2D;
precision highp sampler2DArray;
in vec2 uv;
out vec4 o;
// Every row of the picture comes from a different moment: bottom is now, top is the past.
uniform sampler2DArray hist;
uniform float head, count, span;
vec3 at(float back) {
    back = min(back, count - 1.0);
    float layers = float(textureSize(hist, 0).z);
    return texture(hist, vec3(uv, mod(head - back + layers, layers))).rgb;
}
void main() {
    float t = clamp(uv.y, 0.0, 1.0) * span;
    float i = floor(t);
    o = vec4(mix(at(i), at(i + 1.0), t - i), 1.0);
}
