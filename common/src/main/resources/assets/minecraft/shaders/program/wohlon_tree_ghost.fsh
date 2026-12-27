#version 150
#extension GL_ARB_explicit_attrib_location : enable

#moj_import <volume_march.glsl>
#moj_import <volume_bricks.glsl>

uniform sampler2D DepthSampler;
// Roots, wood and leaves: signed margin to the surface, 128 at the surface, 16 for each block, inside above (WohlonTreeGhost).
uniform sampler3D Margin;
// Tiling 64³ fBm (WohlonNoiseTexture.id3D): the dispersal pattern, and the leaf warp.
uniform sampler3D Warp;

uniform mat4 InvViewProj;
uniform vec2 ScreenSize;
// Grid space: one unit is one block and one voxel, the grid corner at the origin.
uniform vec3 CamLocal;
uniform vec3 BoxMin;
uniform vec3 BoxMax;
// The voxel grid's size; the box reaches past it so the fog can come in from the air around.
uniform vec3 GridSize;
uniform float Strength;
// The Heart in grid space, and the distance from it to the farthest grid corner.
uniform vec3 Heart;
uniform float Reach;
// 0 to 1: how far the ghost has dispersed in, and then out.
uniform vec2 Dispersal;
// Out-dispersal shape: share of the order from the distance to the Heart (the rest is noise), and the edge width.
uniform vec2 OutShape;
// Seconds; the host keeps it bounded for float precision.
uniform float Time;
// 1 when every border voxel of Margin is past the field's reach, so clamped reads outside the grid are empty too.
uniform float EdgeEmpty;
// 0 to 63: moves the step jitter each frame, so the history resolves the grain.
uniform float JitterFrame;
// The bound brick grid: its corner in grid space, and how far a read moves past what its marks hold (WohlonTreeGhost
// binds the settled grid, or the grid of the pull stage that holds the pull and its move).
uniform vec3 BrickOrigin;
uniform float BrickReach;

in vec3 localPos;
in vec3 viewPos;

#ifdef GL_ARB_explicit_attrib_location
layout(location = 0) out vec4 fragColor;
// For the history reprojection (HalfResVolume volumeDepth): R = weighted march distance x coverage, G = coverage.
layout(location = 1) out vec4 volumeDepthOut;
#else
out vec4 fragColor;
vec4 volumeDepthOut;
#endif

const int STEPS = 72;
// Shaded like the ritual root tendrils: a dark, lightly absorbing core and a faint glowing rim.
const float DENSITY = 0.3;
const float OPACITY = 0.5;
const float CORE_SHADE = 0.03;
const float RIM_EMISSION = 0.15;
const float RIM_WIDTH = 0.6;
const float SURFACE_SOFT = 0.6;
// Width of the dispersal edge, as a share of the noise range: larger is a softer, wispier edge.
const float DISPERSE_SOFT = 0.25;
const float DISPERSE_TILE = 40.0;
// Blocks of leaf warp, and the world size of one noise tile.
const float LEAF_WARP = 1.5;
const float WARP_TILE = 24.0;
// Dispersing in, the fog is drawn in from the air: blocks it starts out from the shape, blocks of curl
// on the way, and extra edge softness while it is still far out.
const float PULL_DIST = 8.0;
const float PULL_SWIRL = 3.0;
const float PULL_SOFT = 2.5;
// The tendril colours: cyan at the Heart, firefly green out at the roots.
const vec3 HEART_COLOUR = vec3(0.0, 1.0, 1.0);
const vec3 ROOT_COLOUR = vec3(0.557, 0.831, 0.784);

// Blocks a read can move from its sample on each axis: the pull and its curl, then the leaf warp.
const float PULL_MOVE = PULL_DIST + PULL_SWIRL;
const float LEAF_MOVE = LEAF_WARP;

// With empty edges, every sample farther than pad outside the grid reads only the empty border.
// The step grid stays the box's, so the image does not change.
ivec2 gridSteps(vec3 inv, float t0, float dt, float jitter, float pad) {
    vec3 ga = (vec3(-pad) - CamLocal) * inv;
    vec3 gb = (GridSize + pad - CamLocal) * inv;
    vec3 near = min(ga, gb);
    vec3 far = max(ga, gb);
    float g0 = max(max(near.x, near.y), near.z);
    float g1 = min(min(far.x, far.y), far.z);
    if (isnan(g0) || isnan(g1)) return ivec2(0, STEPS);
    if (g1 < g0) return ivec2(0);
    return vmStepRange(g0, g1, t0, dt, jitter, STEPS);
}

void main() {
    vec2 texCoord = gl_FragCoord.xy / ScreenSize;
    vec3 toFar = localPos - CamLocal;
    float tFar = length(toFar);
    vec3 dir = toFar / tFar;
    vec3 inv = 1.0 / dir;
    float t0 = vmBoxEnter(CamLocal, inv, BoxMin, BoxMax);
    float t1 = vmClipToScene(tFar, texture(DepthSampler, texCoord).r, texCoord, InvViewProj);
    if (t1 <= t0) discard;

    float dt = (t1 - t0) / float(STEPS);
    float jitter = vmIgn(gl_FragCoord.xy + 5.588238 * JitterFrame);
    vec3 emitted = vec3(0.0);
    float through = 1.0;
    // The distance of each sample, weighted by the light and cover it gives the pixel.
    float distSum = 0.0;
    float weightSum = 0.0;
    float pull = 1.0 - Dispersal.x;
    // Settled, the reads stay at the sample (the m0 test below); pulling in, they move by up to move blocks.
    float move = pull > 0.0 ? PULL_MOVE * pull + LEAF_MOVE : 0.0;
    ivec2 steps = EdgeEmpty > 0.5 ? gridSteps(inv, t0, dt, jitter, move + 0.01) : ivec2(0, STEPS);
    vec3 safeInv = vmSafeInv(dir);
    // shownIn is 1 for every n <= 1 once Dispersal.x (1 + DISPERSE_SOFT) >= 1. kept is 1 where the outKey lower bound
    // OutShape.x * r / Reach (n >= 0) passes the out edge; 1e-5 covers the rounding of mix.
    bool allIn = Dispersal.x * (1.0 + DISPERSE_SOFT) >= 1.0;
    float keptFrom = OutShape.x > 0.0 ? (Dispersal.y * (1.0 + OutShape.y) + OutShape.y + 1.0e-5) / OutShape.x : 2.0;
    for (int i = steps.x; i < steps.y; i++) {
        float t = t0 + (float(i) + jitter) * dt;
        vec3 p = CamLocal + dir * t;
        float room = vmBrickRoom(p - BrickOrigin, safeInv, BrickReach);
        if (room > 0.0) {
            i += vmSkipSteps(room, dt) - 1;
            continue;
        }
        // Settled fog with no tree here: skip the warp and noise reads, most of the box is empty. The field
        // stops at -2 blocks, so this tests for that floor; the leaf warp may lose only a sliver of faint rim.
        if (pull <= 0.0) {
            vec3 m0 = texture(Margin, p / GridSize).rgb * 255.0;
            if (max(max(m0.r, m0.g), m0.b) < 128.0 - 1.9 * 16.0) continue;
        }
        float r = length(p - Heart);
        // Dispersal: each point comes in when Dispersal.x passes its noise value, and goes out when
        // Dispersal.y passes a key of noise and distance from the Heart, so the Heart clears first.
        // All in and still kept: shownIn and kept are exactly 1 for any n in [0, 1], so the noise reads are not needed.
        float live = 1.0;
        if (!(allIn && clamp(r / Reach, 0.0, 1.0) >= keptFrom)) {
            float n = clamp((texture(Warp, p / DISPERSE_TILE).r * 0.65 + texture(Warp, p / (DISPERSE_TILE * 0.3) + 0.53).r * 0.35 - 0.5) * 1.8 + 0.5, 0.0, 1.0);
            float shownIn = smoothstep(n - DISPERSE_SOFT, n, Dispersal.x * (1.0 + DISPERSE_SOFT));
            float outKey = mix(n, clamp(r / Reach, 0.0, 1.0), OutShape.x);
            float kept = 1.0 - smoothstep(outKey - OutShape.y, outKey, Dispersal.y * (1.0 + OutShape.y));
            live = shownIn * kept;
            if (live <= 0.0) continue;
        }
        vec3 w = p / WARP_TILE;
        vec3 warp = vec3(texture(Warp, w).r, texture(Warp, w + 0.37).r, texture(Warp, w + 0.71).r) * 2.0 - 1.0;
        // Fog here now is fog that will settle further in: sample the shape back toward the Heart, by
        // less as it arrives, so the mist moves in from the air around the tree and curls on the way.
        vec3 outward = (p - Heart) / max(r, 1.0e-3);
        vec3 q = p - (outward * PULL_DIST + warp * PULL_SWIRL) * pull;
        vec3 m = (texture(Margin, q / GridSize).rgb * 255.0 - 128.0) / 16.0;
        m.b = (texture(Margin, (q + warp * LEAF_WARP) / GridSize).b * 255.0 - 128.0) / 16.0;
        // Past the reach of the field (margin -2) there is no tree; mask after the edge test, as m = 0 is half inside.
        vec3 valid = step(-1.9, m);
        float soft = SURFACE_SOFT + PULL_SOFT * pull;
        vec3 core = smoothstep(-soft, soft, m) * valid;
        vec3 inside = core * live;
        vec3 outside = min(m, 0.0);
        vec3 rim = exp(-outside * outside / (RIM_WIDTH * RIM_WIDTH)) * (1.0 - core) * valid * live;
        float body = max(max(inside.r, inside.g), inside.b);
        float glow = max(max(rim.r, rim.g), rim.b);
        if (body <= 0.0 && glow <= 0.0) continue;
        vec3 colour = mix(HEART_COLOUR, ROOT_COLOUR, smoothstep(0.0, 0.5, r / Reach));
        float pulse = 0.55 + 0.45 * sin(r * 1.2 - Time * 3.0);
        float a = 1.0 - exp(-DENSITY * body * dt);
        emitted += through * (a * colour * CORE_SHADE + colour * glow * RIM_EMISSION * pulse * dt);
        float weight = through * (a + glow * RIM_EMISSION * pulse * dt);
        distSum += weight * t;
        weightSum += weight;
        through *= 1.0 - a;
        if (through < VM_OPAQUE) break;
    }
    float alpha = (1.0 - through) * OPACITY * Strength;
    vec3 outColour = emitted * Strength;
    if (alpha < 0.003 && max(max(outColour.r, outColour.g), outColour.b) < 0.003) discard;
    // Premultiplied (wohlon_tree_ghost.json blend).
    fragColor = vec4(outColour, alpha);
    float cover = clamp(max(alpha, max(max(outColour.r, outColour.g), outColour.b)), 0.0, 1.0);
    volumeDepthOut = vec4(distSum / max(weightSum, 1.0e-6) * cover, cover, 0.0, cover);
}
