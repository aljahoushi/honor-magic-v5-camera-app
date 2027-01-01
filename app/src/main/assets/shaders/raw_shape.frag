#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp usampler2D;
in vec2 uv;
layout(location = 0) out vec4 o;
// Shape of the gathering kernel: round and wide on flat areas, thin and along the line on edges.
uniform sampler2D ref;
uniform vec2 noise;
uniform vec2 sigma;    // smallest and largest width, in sensor pixels
void main() {
    vec2 px = 1.0 / vec2(textureSize(ref, 0));
    float xx = 0.0, yy = 0.0, xy = 0.0, m = 0.0;
    for (int y = -1; y <= 1; y++) for (int x = -1; x <= 1; x++) {
        vec2 s = uv + px * vec2(x, y);
        float gx = texture(ref, s + vec2(px.x, 0)).a - texture(ref, s - vec2(px.x, 0)).a;
        float gy = texture(ref, s + vec2(0, px.y)).a - texture(ref, s - vec2(0, px.y)).a;
        xx += gx * gx; yy += gy * gy; xy += gx * gy; m += texture(ref, s).a;
    }
    m /= 9.0;
    float t = 0.5 * (xx + yy), k = sqrt(max(0.25 * (xx - yy) * (xx - yy) + xy * xy, 0.0));
    float l1 = t + k, l2 = max(t - k, 0.0);
    float n = 9.0 * 0.75 * (noise.x * max(m, 0.0) + noise.y); // gradient energy that noise alone produces
    float edge = smoothstep(1.5, 8.0, l1 / (n + 1e-7));
    float line = edge * (l1 - l2) / (l1 + l2 + 1e-9);
    float a = mix(sigma.y, sigma.x, edge);             // across
    float b = mix(a, sigma.y, line);                    // along
    vec2 v = abs(xy) > 1e-9 ? normalize(vec2(l1 - yy, xy)) : (xx >= yy ? vec2(1, 0) : vec2(0, 1));
    float ia = 1.0 / (a * a), ib = 1.0 / (b * b);
    o = vec4(ia * v.x * v.x + ib * v.y * v.y, (ia - ib) * v.x * v.y, ia * v.y * v.y + ib * v.x * v.x, edge);
}
