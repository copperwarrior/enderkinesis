#version 150

#moj_import <volume_march.glsl>

uniform sampler2D DepthSampler;

uniform mat4 InvViewProj;
uniform vec2 ScreenSize;
// Glyph space: the glyph centre at the origin, X along the line, Y out of the writing plane.
uniform vec3 CamLocal;
uniform vec3 BoxMin;
uniform vec3 BoxMax;
uniform vec3 Colour;
uniform float Emission;
// Gaussian radius of the light about the writing plane.
uniform float Thickness;
// Half the glyph width across the line.
uniform float HalfWidth;
// 1 for a new glyph, 0 when it is gone.
uniform float Fade;

in vec3 localPos;
in vec3 viewPos;

out vec4 fragColor;

const int STEPS = 12;

// Along the line each glyph lights a tent one glyph wide on each side. Tents one glyph apart add up
// to 1, so a trail is one smooth band whose brightness goes from glyph to glyph.
float density(vec3 p) {
    float along = max(1.0 - abs(p.x), 0.0);
    float across = 1.0 - smoothstep(HalfWidth * 0.6, HalfWidth, abs(p.z));
    return along * across * exp(-(p.y * p.y) / (Thickness * Thickness));
}

void main() {
    vec2 texCoord = gl_FragCoord.xy / ScreenSize;
    vec3 toFar = localPos - CamLocal;
    float tFar = length(toFar);
    vec3 dir = toFar / tFar;

    vec3 inv = 1.0 / dir;
    float t0 = vmBoxEnter(CamLocal, inv, BoxMin, BoxMax);
    float t1 = tFar;
    t1 = vmClipToScene(t1, texture(DepthSampler, texCoord).r, texCoord, InvViewProj);
    if (t1 <= t0) discard;

    float jitter = vmIgn(gl_FragCoord.xy);
    float stepLen = (t1 - t0) / float(STEPS);
    float light = 0.0;
    for (int i = 0; i < STEPS; i++) {
        light += density(CamLocal + dir * (t0 + (float(i) + jitter) * stepLen));
    }
    vec3 glow = Colour * (Emission * Fade * light * stepLen);
    if (max(max(glow.r, glow.g), glow.b) < 0.002) discard;
    // Premultiplied output with zero alpha (oarscribe_glyph_light.json blend): the light only adds.
    fragColor = vec4(glow, 0.0);
}
