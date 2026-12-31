#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;
in vec2 uv;
layout(location = 0) out vec4 o;
// Scene brightness in stops (r) and its square (g), for the tone map.
uniform sampler2D src, shading;
uniform vec3 wb, lum;
void main() {
    vec4 s = texture(shading, uv);
    float l = log2(max(dot(texture(src, uv).rgb * s.rgb * wb, lum), 3e-5));
    o = vec4(l, l * l, 0.0, 1.0);
}
