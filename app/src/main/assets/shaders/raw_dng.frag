#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;
in vec2 uv;
layout(location = 0) out vec4 o;
uniform sampler2D lin, shading;
uniform vec2 origin, size;
uniform float scale, gain;
uniform int pad;
void main() {
    vec2 at = (origin + gl_FragCoord.xy / scale) / size;
    o = vec4(clamp(texelFetch(lin, ivec2(gl_FragCoord.xy) + ivec2(0, pad), 0).rgb * texture(shading, at).rgb * gain, 0.0, 1.0), 1.0);
}
