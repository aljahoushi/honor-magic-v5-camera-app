#version 300 es
precision highp float;
precision highp sampler2D;
in vec2 uv;
out vec4 o;
// Averages frames in linear light; moving areas fall back to newer frames. a: frames gathered / 256.
uniform sampler2D frame, state;
uniform float limit, reset;
void main() {
    vec3 f = pow(texture(frame, uv).rgb, vec3(2.2));
    vec4 s = texture(state, uv);
    if (reset > 0.5) { o = vec4(f, 1.0 / 256.0); return; }
    // Compare small neighbourhoods, otherwise single-pixel noise looks like movement.
    vec2 px = 2.0 / vec2(textureSize(frame, 0));
    vec3 fa = vec3(0.0), sa = vec3(0.0);
    for (int y = -1; y <= 1; y++) for (int x = -1; x <= 1; x++) {
        vec2 q = uv + px * vec2(x, y);
        fa += pow(texture(frame, q).rgb, vec3(2.2));
        sa += texture(state, q).rgb;
    }
    float diff = dot(abs(fa - sa), vec3(1.0)) / (dot(sa, vec3(1.0)) + 0.05);
    float n = s.a * 256.0;
    n = mix(n, min(n, 3.0), smoothstep(0.5, 1.1, diff));
    n = min(n + 1.0, limit);
    o = vec4(mix(s.rgb, f, 1.0 / n), n / 256.0);
}
