#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;
in vec2 uv;
layout(location = 0) out vec4 o;
//#include look
// Merged sensor light to a finished picture. rgb: Display P3. a: how much brighter an HDR screen should go.
uniform sampler2D lin, shading, base;
uniform vec2 origin, size, noise;
uniform float scale, ev, lift, hold, quiet, crisp;
uniform int pad;
uniform vec3 wb;
uniform mat3 ccm;
const vec3 LUM = vec3(0.2126, 0.7152, 0.0722);
ivec2 last;
vec3 at(ivec2 p) { return texelFetch(lin, clamp(p, ivec2(0), last), 0).rgb * wb; }
float grey(vec3 c) { return dot(c, vec3(0.25, 0.5, 0.25)); }
float shoulder(float x) { return x < 0.6 ? x : 0.6 + 0.4 * (1.0 - exp(-(x - 0.6) / 0.4)); }
void main() {
    last = textureSize(lin, 0) - 1;
    ivec2 p = ivec2(gl_FragCoord.xy) + ivec2(0, pad);
    vec2 u = (origin + gl_FragCoord.xy / scale) / size;
    vec3 raw = texelFetch(lin, p, 0).rgb, c = raw * wb;
    float y = grey(c);
    float sd = sqrt(noise.x * max(y, 0.0) + noise.y) * quiet;

    // Colour noise is averaged over a wide area wherever brightness agrees; brightness detail is left alone.
    vec3 cs = vec3(0.0); float cw = 0.0, bs = 0.0, bw = 0.0, ns = 0.0, nw = 0.0;
    for (int j = -2; j <= 2; j++) for (int i = -2; i <= 2; i++) {
        vec3 q = at(p + ivec2(i, j) * 3);
        float d = (grey(q) - y) / (3.0 * sd + 0.04 * y + 1e-5), k = exp(-d * d);
        cs += (q - grey(q)) * k; cw += k;
        float t = grey(at(p + ivec2(i, j))), g = exp(-float(i * i + j * j) / 2.2);
        bs += t * g; bw += g;
        float e = (t - y) / (2.0 * sd + 1e-6), n = g * exp(-e * e);
        ns += t * n; nw += n;
    }
    float before = y;
    float calm = ns / nw, high = y - bs / bw;
    y = mix(y, calm, clamp(sd / (0.02 * y + 1e-5), 0.0, 0.85));
    y += crisp * sign(high) * max(abs(high) - 1.5 * sd, 0.0);
    y = max(y, 0.35 * max(before, 0.0));
vec3 tint = cs / cw;
    // In deep shadow, colour that is no stronger than the leftover noise is noise.
    tint *= dot(tint, tint) / (dot(tint, tint) + 2.5 * sd * sd + 1e-12);
    c = y + tint * clamp(y / max(before, 1e-5), 0.0, 1.2); // colour follows brightness, or sharpened blacks turn blue


    float top = max(raw.r, max(raw.g, raw.b));
    c = mix(c, vec3(max(c.r, max(c.g, c.b))), smoothstep(0.90, 0.99, top)); // blown areas stay white, never pink
    c = ccm * (c * texture(shading, u).rgb);

    float Y = max(dot(c, LUM), 3e-5), L = log2(Y) + ev;
    vec2 ab = texture(base, u).rg;
    float b = ab.x * (L - ev) + ab.y + ev;
    const float P = -2.47; // middle grey
    float t = smoothstep(-1.5, 1.5, b - P), detail = (L - b) * 1.08;
    float sdr = shoulder(exp2(P + (b - P) * mix(lift, hold, t) + detail));
    float hdr = exp2(P + (b - P) * mix(lift, mix(hold, 1.0, 0.6), t) + detail);
    c *= sdr / Y;
    float m = max(c.r, max(c.g, c.b));
    if (m > 1.0) c = sdr + (c - sdr) * clamp((1.0 - sdr) / max(m - sdr, 1e-5), 0.0, 1.0);

    c = mat3(0.8225, 0.0332, 0.0171, 0.1774, 0.9669, 0.0724, 0.0, 0.0, 0.9108) * c; // sRGB to Display P3 primaries
    c = clamp(c, 0.0, 1.0);
    c = mix(12.92 * c, 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, c));
    c = applyLook(c);
    float dither = fract(52.9829189 * fract(dot(gl_FragCoord.xy + origin, vec2(0.06711056, 0.00583715)))) - 0.5;
    float boost = mix(1.0, clamp(hdr / sdr, 1.0, 4.0), smoothstep(0.35, 0.9, sdr));
    o = vec4(c + dither / 255.0, log2(boost) * 0.5);
}
