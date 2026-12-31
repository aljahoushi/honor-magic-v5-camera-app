#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES cam;
uniform mat4 texM;
uniform mat2 rot;
in vec2 uv;
out vec4 o;
void main() {
    vec2 p = rot * (uv - 0.5) + 0.5;
    o = vec4(texture(cam, (texM * vec4(p, 0.0, 1.0)).xy).rgb, 1.0);
}
