// Shared by the viewfinder and the finished photo, so what you frame is what you get.
uniform vec4 lookA;   // contrast, saturation, warmth split, fade
uniform float mono;
vec3 applyLook(vec3 g) { // display-encoded in and out
    g = clamp(g, 0.0, 1.0);
    if (mono > 0.5) g = vec3(dot(g, vec3(0.38, 0.47, 0.15)));
    g = mix(g, g * g * (3.0 - 2.0 * g), lookA.x);
    float y = dot(g, vec3(0.25, 0.65, 0.10));
    g = y + (g - y) * lookA.y;
    g += lookA.z * mix(vec3(-0.018, 0.004, 0.028), vec3(0.030, 0.008, -0.030), smoothstep(0.15, 0.75, y));
    return clamp(g * (1.0 - lookA.w) + lookA.w * vec3(0.55, 0.52, 0.50), 0.0, 1.0);
}
