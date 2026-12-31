#version 300 es
precision highp float;
precision highp sampler2D;
in vec2 uv;
out vec4 o;
// Linear Eulerian motion magnification on two spatial bands.
uniform sampler2D frame, band, band2;
uniform float k;
const vec3 L = vec3(0.299, 0.587, 0.114);
void main() {
    vec3 f = texture(frame, uv).rgb;
    float coarse = dot(texture(band2, uv).rgb, L);
    float fine = dot(texture(band, uv).rgb, L) - coarse;
    fine = sign(fine) * max(abs(fine) - 0.0015, 0.0); // core out sensor noise
    float d = mix(8.0, 45.0, k) * (fine + 0.6 * coarse);
    d = 0.45 * d / (1.0 + abs(d));
    o = vec4(clamp(f + d, 0.0, 1.0), 1.0);
}
