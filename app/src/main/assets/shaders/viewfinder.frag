#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;
in vec2 uv;
out vec4 o;
//#include look
uniform sampler2D frame;
uniform vec2 px;
uniform float peak, zebra;
void main() {
    vec3 f = texture(frame, uv).rgb;
    o = vec4(applyLook(f), 1.0);
    if (peak > 0.5) {
        float a = dot(f, vec3(0.333));
        float e = abs(a - dot(texture(frame, uv + vec2(px.x, 0)).rgb, vec3(0.333))) + abs(a - dot(texture(frame, uv + vec2(0, px.y)).rgb, vec3(0.333)));
        o.rgb = mix(o.rgb, vec3(1.0, 0.69, 0.0), smoothstep(0.07, 0.14, e));
    }
    if (zebra > 0.5 && min(f.r, min(f.g, f.b)) > 0.985 && fract((gl_FragCoord.x + gl_FragCoord.y) / 24.0) < 0.16) o.rgb *= 0.45;
}
