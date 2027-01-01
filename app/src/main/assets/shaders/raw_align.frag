#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp usampler2D;
in vec2 uv;
layout(location = 0) out vec4 o;
// Coarse-to-fine tile matching with a sub-pixel finish. rg: where this tile went, in pixels of this level.
uniform sampler2D ref, alt, prev;
uniform float up;      // scale from the previous level's offsets; 0 at the coarsest level
uniform int radius;
uniform float fine;    // 1 on the last level
const int TILE = 8;
ivec2 size;
float cost(ivec2 c, ivec2 d) {
    float s = 0.0;
    for (int y = -8; y < 8; y++) for (int x = -8; x < 8; x++) {
        ivec2 p = clamp(c + ivec2(x, y), ivec2(0), size - 1);
        float e = texelFetch(ref, p, 0).a - texelFetch(alt, clamp(p + d, ivec2(0), size - 1), 0).a;
        s += e * e;
    }
    return s;
}
void main() {
    size = textureSize(ref, 0);
    ivec2 c = ivec2(gl_FragCoord.xy) * TILE + TILE / 2;
    ivec2 best = ivec2(0);
    float low = 1e30;
    if (up > 0.0) {
        ivec2 ps = textureSize(prev, 0);
        vec2 f = gl_FragCoord.xy / up;
        for (int i = 0; i < 4; i++) {
            ivec2 q = clamp(ivec2(floor(f - 0.5)) + ivec2(i & 1, i >> 1), ivec2(0), ps - 1);
            ivec2 d = ivec2(round(texelFetch(prev, q, 0).rg * up));
            float k = cost(c, d);
            if (k < low) { low = k; best = d; }
        }
    }
    ivec2 mid = best;
    for (int y = -radius; y <= radius; y++) for (int x = -radius; x <= radius; x++) {
        ivec2 d = mid + ivec2(x, y);
        float k = cost(c, d);
        if (k < low) { low = k; best = d; }
    }
    vec2 r = vec2(best);
    float l = cost(c, best - ivec2(1, 0)), g = cost(c, best + ivec2(1, 0));
    float b = cost(c, best - ivec2(0, 1)), t = cost(c, best + ivec2(0, 1));
    vec2 curve = vec2(l + g, b + t) - 2.0 * low;
    r += clamp(0.5 * vec2(l - g, b - t) / max(curve, vec2(1e-9)), -0.5, 0.5) * step(1e-9, curve);
    if (fine > 0.5) { // Lucas-Kanade: solve for the shift that best explains the remaining difference
        vec2 px = 1.0 / vec2(size), start = r;
        for (int k = 0; k < 4; k++) {
            float xx = 0.0, xy = 0.0, yy = 0.0; vec2 e = vec2(0.0);
            for (int y = -8; y < 8; y++) for (int x = -8; x < 8; x++) {
                vec2 q = vec2(c + ivec2(x, y)) + 0.5;
                vec2 s = (q + r) * px;
                float d = texture(ref, q * px).a - texture(alt, s).a;
                vec2 h = 0.5 * vec2(texture(alt, s + vec2(px.x, 0)).a - texture(alt, s - vec2(px.x, 0)).a,
                                    texture(alt, s + vec2(0, px.y)).a - texture(alt, s - vec2(0, px.y)).a);
                xx += h.x * h.x; xy += h.x * h.y; yy += h.y * h.y; e += h * d;
            }
            float ease = 0.02 * (xx + yy) + 1e-6; // keeps featureless tiles from wandering
            xx += ease; yy += ease;
            r += vec2(yy * e.x - xy * e.y, xx * e.y - xy * e.x) / (xx * yy - xy * xy);
        }
        r = clamp(r, start - 1.0, start + 1.0);
    }
    o = vec4(r, 0.0, 1.0);
}
