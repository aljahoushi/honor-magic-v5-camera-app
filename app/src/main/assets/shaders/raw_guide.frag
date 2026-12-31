#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp usampler2D;
in vec2 uv;
layout(location = 0) out vec4 o;
// Half-size colour picture straight from the 2x2 sensor mosaic. a: grey, used for alignment.
uniform usampler2D raw;
uniform ivec4 cfa;   // colour (0 r, 1 g, 2 b) of each mosaic position
uniform vec4 black;
uniform float white;
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy) * 2;
    vec3 c = vec3(0.0);
    for (int i = 0; i < 4; i++) {
        float v = (float(texelFetch(raw, p + ivec2(i & 1, i >> 1), 0).r) - black[i]) / (white - black[i]);
        if (cfa[i] == 1) c.g += v * 0.5; else c[cfa[i]] = v;
    }
    o = vec4(c, dot(c, vec3(0.25, 0.5, 0.25)));
}
