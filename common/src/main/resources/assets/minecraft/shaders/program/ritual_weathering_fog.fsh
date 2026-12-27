#version 150

#moj_import <volume_march.glsl>
#moj_import <volume_noise.glsl>

uniform sampler2D DepthSampler;

uniform mat4 InvViewProj;
uniform vec2 ScreenSize;
uniform vec3 CamLocal;
uniform vec3 BoxMin;
uniform vec3 BoxMax;
// Box space: the rite's centre is x = z = 0, and y = 0 is the floor it stands on.
uniform float Time;
// How far the fog has spread from the rite, in blocks; Fade thins all of it at the end.
uniform float Front;
uniform float Fade;
uniform float Radius;
// The light the fog stands in, so it does not glow at night.
uniform float Brightness;
uniform vec3 FogColour;

in vec3 localPos;
in vec3 viewPos;

out vec4 fragColor;

const int STEPS = 32;
// Low: a thin haze the world shows through.
const float DENSITY = 0.11;
const float LAYER_HEIGHT = 3.2;
const float FRONT_FEATHER = 3.0;
const float RAGGED = 3.5;
const float RIM = 3.0;
// RAGGED / 2, the most the noise moves the front, plus float slack.
const float FRONT_REACH = RAGGED * 0.5 + 0.01;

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
    if (t1 <= t0 || Fade <= 0.0) discard;

    float dt = (t1 - t0) / float(STEPS);
    float jitter = vmIgn(gl_FragCoord.xy);
    vec3 drift = vec3(Time * 0.05, Time * 0.01, Time * 0.03);
    vec3 emitted = vec3(0.0);
    float through = 1.0;
    // The ragged front lies in Front +- FRONT_REACH: no fog past its far side, all of the spread inside its near side.
    float outer = min(Front + FRONT_REACH, Radius);
    ivec2 steps = vmSpanSteps(vmDiskSpan(CamLocal.xz, dir.xz, outer * outer * 1.002), t0, dt, jitter, STEPS);
    float light = max(max(FogColour.r, FogColour.g), FogColour.b) * Brightness;
    float behind = max(light, 1.0);
    float spent = 0.0;
    for (int i = steps.x; i < steps.y; i++) {
        float t = t0 + (float(i) + jitter) * dt;
        vec3 p = CamLocal + dir * t;
        float r = length(p.xz);
        if (r >= outer) continue;
        float rim = 1.0 - smoothstep(Radius - RIM, Radius, r);
        // Thickest just above the floor, thinning upward; the box bottom fades in below the floor.
        float layer = exp(-max(p.y, 0.0) / LAYER_HEIGHT) * smoothstep(BoxMin.y, BoxMin.y + 1.5, p.y)
            * (1.0 - smoothstep(BoxMax.y - 2.0, BoxMax.y, p.y));
        float spreadMax = 1.0 - smoothstep(Front + FRONT_REACH - FRONT_FEATHER, Front + FRONT_REACH, r);
        float aMax = 1.0 - exp(-DENSITY * spreadMax * rim * layer * Fade * dt);
        if (vmSkipWithin(vmSkipBound(through, light * aMax, aMax, behind), spent)) continue;
        float spread = 1.0;
        if (r > Front - FRONT_REACH - FRONT_FEATHER) {
            // The front is ragged, so the fog creeps out in tongues and not as a clean ring.
            // (cos, sin) of atan(p.z, p.x).
            vec2 around = r > 0.0 ? p.xz / r : vec2(1.0, 0.0);
            float front = Front + (vmNoise(vec3(around * 2.0, Time * 0.1)) - 0.5) * RAGGED;
            spread = 1.0 - smoothstep(front - FRONT_FEATHER, front, r);
        }
        float wisps = smoothstep(0.3, 0.75, vmFbmWisps(p * 0.2 + drift));
        float d = DENSITY * spread * rim * layer * wisps * Fade;
        float a = 1.0 - exp(-d * dt);
        emitted += through * FogColour * Brightness * a;
        through *= 1.0 - a;
        if (through < VM_OPAQUE) break;
    }
    float alpha = 1.0 - through;
    if (alpha < 0.003) discard;
    fragColor = vec4(emitted, alpha);
}
