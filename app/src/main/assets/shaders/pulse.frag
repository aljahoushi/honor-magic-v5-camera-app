#version 300 es
precision highp float;
precision highp sampler2D;
in vec2 uv;
out vec4 o;
// Eulerian colour magnification: band is the 0.7-3 Hz band, where a heartbeat lives.
uniform sampler2D frame, band;
uniform float k;
void main() {
    vec3 f = texture(frame, uv).rgb;
    vec3 d = texture(band, uv).rgb;
    d *= mix(40.0, 160.0, k);
    d = 0.35 * d / (1.0 + abs(d));
    o = vec4(clamp(f + d, 0.0, 1.0), 1.0);
}
