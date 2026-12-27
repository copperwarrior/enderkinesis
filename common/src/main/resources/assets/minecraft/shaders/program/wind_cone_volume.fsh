#version 150

#moj_import <volume_march.glsl>
#moj_import <volume_noise.glsl>

uniform sampler2D DepthSampler;

uniform mat4 InvViewProj;
uniform vec2 ScreenSize;
// Cone space: the casting hand at the origin, the stream along +X.
uniform vec3 CamLocal;
uniform vec3 BoxMin;
uniform vec3 BoxMax;
uniform float Range;
uniform float TanHalf;
uniform float ApexRadius;
// Seconds since the cast started.
uniform float Time;
uniform float Strength;
uniform vec3 Colour;
uniform float Emission;
uniform float Absorption;
// Blocks per second along the axis.
uniform float FlowSpeed;
// Radians per block along the axis.
uniform float Twist;
// Radians per second about the axis.
uniform float SpinRate;
// Lateral slope of the lagging tail at the far end. The centre line leaves the hand along +X and
// bends quadratically, so it reaches (Range, Bend * Range).
uniform vec2 Bend;
uniform float FadeIn;
// Share of Range where the far fade begins.
uniform float FadeOutStart;

in vec3 localPos;
in vec3 viewPos;

out vec4 fragColor;

const int STEPS = 24;
// Noise cells per block along the axis; low, so the gusts read as long streaks.
const float AXIAL_FREQ = 0.18;
// Noise cells across the cone radius; in cone-relative units, so the gusts widen with the cone.
const float RADIAL_FREQ = 2.2;
// The same flow spreads over a wider cross-section further out.
const float SPREAD_DIM = 0.12;

// Returns the density at p; core is 1 on the axis and 0 at the cone wall.
float density(vec3 p, out float core) {
    core = 0.0;
    float radius = p.x * TanHalf + ApexRadius;
    vec2 yz = p.yz - Bend * (p.x * p.x / Range);
    float r = length(yz) / radius;
    if (p.x <= 0.0 || p.x >= Range || r >= 1.0) return 0.0;
    core = 1.0 - r;
    // Reaches zero with zero slope at the wall, so the cone has no visible lip.
    float wall = 1.0 - r * r;
    float envelope = exp(-2.0 * r * r) * wall * wall
        * smoothstep(0.0, FadeIn, p.x)
        * (1.0 - smoothstep(FadeOutStart * Range, Range, p.x))
        / (1.0 + p.x * SPREAD_DIM);
    float angle = Twist * p.x - SpinRate * Time;
    float c = cos(angle);
    float s = sin(angle);
    vec2 q = mat2(c, -s, s, c) * (yz / radius);
    vec3 n = vec3((p.x - Time * FlowSpeed) * AXIAL_FREQ, q * RADIAL_FREQ);
    float f = vmFbmGusts(n);
    return envelope * smoothstep(0.25, 0.9, f);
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
    vec3 emitted = vec3(0.0);
    float through = 1.0;
    // Density is 0 off 0 < x < Range, and past the widest cone radius from the axis at its most bend.
    float reach = max(Range * TanHalf, 0.0) + ApexRadius + length(Bend) * Range;
    vec2 span = vmDiskSpan(CamLocal.yz, dir.yz, reach * reach * 1.002);
    if (abs(dir.x) > 1.0e-6) {
        vec2 slab = vec2(-CamLocal.x, Range - CamLocal.x) / dir.x;
        span = vec2(max(span.x, min(slab.x, slab.y)), min(span.y, max(slab.x, slab.y)));
    }
    ivec2 steps = vmSpanSteps(span, t0, stepLen, jitter, STEPS);
    for (int i = steps.x; i < steps.y; i++) {
        vec3 p = CamLocal + dir * (t0 + (float(i) + jitter) * stepLen);
        float core;
        float d = density(p, core) * Strength;
        if (d <= 0.0) continue;
        vec3 c = mix(Colour, vec3(1.0), core * core * 0.5);
        emitted += through * c * d * Emission * stepLen;
        through *= exp(-d * Absorption * stepLen);
        if (through < VM_OPAQUE) break;
    }
    float alpha = 1.0 - through;
    if (alpha < 0.004 && max(max(emitted.r, emitted.g), emitted.b) < 0.004) discard;
    // Premultiplied output (wind_cone_volume.json blend): the haze covers a little, the glow adds light.
    fragColor = vec4(emitted, alpha);
}
