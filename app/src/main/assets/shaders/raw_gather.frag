#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp usampler2D;
in vec2 uv;
layout(location = 0) out vec4 sum;
layout(location = 1) out vec4 weight;
// Adds one frame's real sensor samples to the final grid. No colour is ever invented where some
// frame actually measured it; sub-pixel hand shake is what fills the gaps between samples.
uniform usampler2D raw;
uniform sampler2D flow, trust, shape;
uniform ivec4 cfa;
uniform vec4 black;
uniform float white, scale, isRef;
uniform vec2 origin;   // sensor pixel under this strip's lower-left corner
void main() {
    ivec2 size = textureSize(raw, 0);
    vec2 p = origin + gl_FragCoord.xy / scale;
    vec2 at = p / vec2(size);
    vec3 k = texture(shape, at).rgb;
    float r = 1.0;
    vec2 q = p;
    if (isRef < 0.5) {
        vec2 px = 1.0 / vec2(textureSize(trust, 0));
        r = min(texture(trust, at).r, min(min(texture(trust, at + vec2(px.x, 0)).r, texture(trust, at - vec2(px.x, 0)).r),
                min(texture(trust, at + vec2(0, px.y)).r, texture(trust, at - vec2(0, px.y)).r)));
        q += texture(flow, at).rg * 2.0;
        if (r <= 0.0) { sum = vec4(0.0); weight = vec4(0.0); return; }
    }
    ivec2 c = ivec2(floor(q));
    vec3 s = vec3(0.0), w = vec3(0.0);
    int n = isRef > 0.5 ? 2 : 1;
    for (int y = -n; y <= n; y++) for (int x = -n; x <= n; x++) {
        ivec2 i = c + ivec2(x, y);
        if (any(lessThan(i, ivec2(0))) || any(greaterThanEqual(i, size))) continue;
        vec2 d = vec2(i) + 0.5 - q;
        float g = exp(-0.5 * (k.x * d.x * d.x + 2.0 * k.y * d.x * d.y + k.z * d.y * d.y)) * r;
        g += isRef * 0.004 * exp(-dot(d, d)); // soft safety net where nothing else could be trusted
        int m = (i.x & 1) + (i.y & 1) * 2;
        float v = (float(texelFetch(raw, i, 0).r) - black[m]) / (white - black[m]);
        s[cfa[m]] += v * g; w[cfa[m]] += g;
    }
    sum = vec4(s, 0.0);
    weight = vec4(w, 0.0);
}
