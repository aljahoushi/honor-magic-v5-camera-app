#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp usampler2D;
in vec2 uv;
layout(location = 0) out vec4 o;
// How far each spot of a frame can be believed: differences beyond noise mean something moved.
uniform sampler2D ref, alt, flow;
uniform vec2 noise;    // variance = noise.x * signal + noise.y
void main() {
    vec2 px = 1.0 / vec2(textureSize(ref, 0));
    vec2 d = texture(flow, uv).rg * px;
    vec3 m = vec3(0.0), q = vec3(0.0), a = vec3(0.0);
    for (int y = -1; y <= 1; y++) for (int x = -1; x <= 1; x++) {
        vec2 s = uv + px * vec2(x, y);
        vec3 r = texture(ref, s).rgb;
        m += r; q += r * r; a += texture(alt, s + d).rgb;
    }
    m /= 9.0; a /= 9.0; q = max(q / 9.0 - m * m, 0.0);
    vec3 n = noise.x * max(m, 0.0) + noise.y;
    vec3 e = m - a;
    vec3 expected = n * 0.23 + 0.2 * max(q - n, 0.0) + 2e-7;
    float z = dot(e * e / expected, vec3(1.0)) / 3.0;
    vec2 to = uv + d;
    float inside = step(0.0, min(min(to.x, to.y), min(1.0 - to.x, 1.0 - to.y)));
    o = vec4(clamp(1.7 * exp(-z / 5.0) - 0.2, 0.0, 1.0) * inside);
}
