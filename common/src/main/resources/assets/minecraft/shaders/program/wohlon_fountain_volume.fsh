#version 150

#moj_import <volume_march.glsl>
#moj_import <volume_noise.glsl>

uniform sampler2D DepthSampler;

uniform mat4 InvViewProj;
uniform vec2 ScreenSize;
uniform vec3 CamLocal;
uniform vec3 BoxMin;
uniform vec3 BoxMax;
// Box space: the spring axis is x = z = 0, y = 0 is where the spring wells up.
uniform float Time;
uniform float Surface;
// 0 to 1 while an offered item charges; Burst flashes when it is ready.
uniform float Charge;
uniform float Burst;
// How far the turbulence has risen; accumulated on the CPU so a charge changes its speed without a jump.
uniform float Rise;
uniform vec3 MistColour;

in vec3 localPos;
in vec3 viewPos;

out vec4 fragColor;

const int STEPS = 36;
const float MIST_DENSITY = 1.2;
const float MIST_EMISSION = 0.45;
const float OPACITY = 0.55;
// Scales the whole mist field.
const float DENSITY = 0.3;
// Density reaches 0 this far inside the box, so its faces never cut the volume.
const float EDGE_FADE = 1.2;

float sceneDistance(sampler2D sampler, vec2 texCoord) {
    float depth = texture(sampler, texCoord).r;
    if (depth >= 1.0) return 1.0e6;
    vec4 scene = InvViewProj * vec4(vec3(texCoord, depth) * 2.0 - 1.0, 1.0);
    return length(scene.xyz / scene.w);
}

void main() {
    vec2 texCoord = gl_FragCoord.xy / ScreenSize;
    vec3 toFar = localPos - CamLocal;
    float tFar = length(toFar);
    vec3 dir = toFar / tFar;
    vec3 inv = 1.0 / dir;
    float t0 = vmBoxEnter(CamLocal, inv, BoxMin, BoxMax);
    float t1 = min(tFar, sceneDistance(DepthSampler, texCoord));
    if (t1 <= t0) discard;

    float dt = (t1 - t0) / float(STEPS);
    float jitter = vmIgn(gl_FragCoord.xy);
    float energy = 1.0 + 0.3 * Charge + 0.5 * Burst;
    vec3 emitted = vec3(0.0);
    float through = 1.0;
    // Mist only above the well (below it under is 1) and inside the side fade (edge is 0 at BoxMax.x).
    vec2 span = vmDiskSpan(CamLocal.xz, dir.xz, BoxMax.x * BoxMax.x * 1.002);
    float tWell = (Surface - 0.15 - CamLocal.y) / dir.y;
    if (dir.y > 1.0e-6) span.x = max(span.x, tWell);
    else if (dir.y < -1.0e-6) span.y = min(span.y, tWell);
    ivec2 steps = vmSpanSteps(span, t0, dt, jitter, STEPS);
    float lightMax = max(max(MistColour.r, MistColour.g), MistColour.b) * MIST_EMISSION * energy;
    // Later samples add at most lightMax * DENSITY a block over the path; the scene shows through at most OPACITY.
    float behind = lightMax * DENSITY * (t1 - t0) + OPACITY;
    float spent = 0.0;
    for (int i = steps.x; i < steps.y; i++) {
        float t = t0 + (float(i) + jitter) * dt;
        vec3 p = CamLocal + dir * t;
        float r = length(p.xz);
        float under = 1.0 - smoothstep(Surface - 0.15, Surface + 0.05, p.y);
        float above = p.y - Surface;
        float mistR = 0.9 + 0.6 * max(above, 0.0) + 0.2 * Charge + 0.3 * Burst;
        float plume = exp(-max(above, 0.0) * 1.4 / (1.0 + 0.3 * Charge + 0.4 * Burst));
        float gauss = exp(-r * r / (mistR * mistR));
        // Radial at the sides, so no square corners show; the water surface already ends the mist below.
        float edge = (1.0 - smoothstep(BoxMax.x - EDGE_FADE, BoxMax.x, r)) * (1.0 - smoothstep(BoxMax.y - EDGE_FADE, BoxMax.y, p.y));
        float mistMax = (1.0 - under) * gauss * plume * edge * DENSITY;
        if (mistMax <= 0.0) continue;
        float aMax = 1.0 - exp(-mistMax * MIST_DENSITY * dt);
        if (vmSkipWithin(vmSkipBound(through, lightMax * mistMax * dt, 0.5 * aMax, behind), spent)) continue;

        // The field scrolls up and twists, so the upwelling churns instead of drifting.
        float twist = Time * 1.3 + p.y * 0.8;
        vec3 q = vec3(p.x * cos(twist) - p.z * sin(twist), p.y, p.x * sin(twist) + p.z * cos(twist));
        float turb = vmFbmWisps(q * vec3(1.8, 1.1, 1.8) - vec3(0.0, Rise, 0.0));
        float mist = (1.0 - under) * gauss * plume * smoothstep(0.3, 0.75, turb);
        mist *= edge * DENSITY;
        float a = 1.0 - exp(-mist * MIST_DENSITY * dt);
        vec3 light = MistColour * mist * MIST_EMISSION * energy;
        emitted += through * light * dt;
        through *= 1.0 - a * 0.5;
        if (through < VM_OPAQUE) break;
    }
    float alpha = (1.0 - through) * OPACITY;
    if (alpha < 0.003 && max(max(emitted.r, emitted.g), emitted.b) < 0.003) discard;
    fragColor = vec4(emitted, alpha);
}
