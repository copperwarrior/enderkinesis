#version 150

#moj_import <volume_march.glsl>

uniform sampler2D DepthSampler;

uniform mat4 InvViewProj;
uniform vec2 ScreenSize;
// Trail space: the prey at the origin, the hand at (TrailLength, 0, 0).
uniform vec3 CamLocal;
uniform vec3 BoxMin;
uniform vec3 BoxMax;
uniform float TrailLength;
uniform float Radius;
// Seconds since the Eat started.
uniform float Time;
uniform float Strength;
uniform vec3 Colour;

in vec3 localPos;
in vec3 viewPos;

out vec4 fragColor;

const int STEPS = 20;
// Blocks per second that the bright knots run from the prey to the hand.
const float FLOW = 3.0;
// Knots per block along the trail.
const float KNOTS = 1.6;

// Glow at p: a soft tube round the segment, brightest in knots that run toward the hand.
float glow(vec3 p) {
    float x = clamp(p.x, 0.0, TrailLength);
    float r = length(p - vec3(x, 0.0, 0.0)) / Radius;
    if (r >= 3.0) return 0.0;
    float tube = exp(-r * r);
    float knots = 0.55 + 0.45 * sin((p.x - Time * FLOW) * KNOTS * 6.2831853);
    // Thin at the prey, full at the hand: the name is drawn in.
    float pull = 0.35 + 0.65 * smoothstep(0.0, TrailLength, p.x);
    return tube * knots * pull;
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

    float stepLen = (t1 - t0) / float(STEPS);
    float jitter = vmIgn(gl_FragCoord.xy);
    float sum = 0.0;
    float core = 0.0;
    for (int i = 0; i < STEPS; i++) {
        float g = glow(CamLocal + dir * (t0 + (float(i) + jitter) * stepLen));
        sum += g;
        core = max(core, g);
    }
    float light = sum * stepLen * Strength / Radius;
    if (light < 0.004) discard;
    // Bright: the core goes toward white.
    vec3 c = mix(Colour, vec3(1.0), clamp(core * core, 0.0, 1.0) * 0.6);
    // Additive (name_eater_glow_trail.json blend): emission only, alpha 0.
    fragColor = vec4(c * light, 0.0);
}
