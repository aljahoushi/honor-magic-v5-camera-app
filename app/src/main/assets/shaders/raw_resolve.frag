#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp usampler2D;
in vec2 uv;
layout(location = 0) out vec4 o;
uniform sampler2D sum, weight;
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    vec3 w = texelFetch(weight, p, 0).rgb;
    o = vec4(texelFetch(sum, p, 0).rgb / max(w, vec3(1e-6)), w.g);
}
