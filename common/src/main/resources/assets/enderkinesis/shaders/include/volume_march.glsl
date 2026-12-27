// Shared ray-march helpers for the volume programs; VolumeEffect expands the #moj_import.

// Below this transmittance the rest of the march changes the pixel by less than 1/255.
const float VM_OPAQUE = 1.0 / 255.0;
// How far a linear 3D texture read reaches past the texel centres it blends, in texels on each axis.
const float VM_LINEAR_REACH = 1.0;

// Interleaved gradient noise.
float vmIgn(vec2 pos) {
    return fract(52.9829189 * fract(dot(pos, vec2(0.06711056, 0.00583715))));
}

// 1 / dir, with a near-zero part kept finite: 0 * inf in a box test is NaN, which draws black.
vec3 vmSafeInv(vec3 dir) {
    return 1.0 / mix(dir, vec3(1.0e-6), lessThan(abs(dir), vec3(1.0e-6)));
}

// t, cut at the scene surface; a depth of 1 is the far plane and cuts nothing.
float vmClipToScene(float t, float depth, vec2 uv, mat4 invViewProj) {
    if (depth >= 1.0) return t;
    vec4 scene = invViewProj * vec4(vec3(uv, depth) * 2.0 - 1.0, 1.0);
    return min(t, length(scene.xyz / scene.w));
}

// Where the ray from ro (1 / direction = inv) goes into the box, not before 0.
float vmBoxEnter(vec3 ro, vec3 inv, vec3 boxMin, vec3 boxMax) {
    vec3 tMin = min((boxMin - ro) * inv, (boxMax - ro) * inv);
    return max(max(max(tMin.x, tMin.y), tMin.z), 0.0);
}

// Indices of the march samples t0 + (i + jitter) * dt that can lie in [tA, tB], one more on each side for float error.
ivec2 vmStepRange(float tA, float tB, float t0, float dt, float jitter, int steps) {
    vec2 r = vec2(floor((tA - t0) / dt - jitter) - 1.0, floor((tB - t0) / dt - jitter) + 2.0);
    return ivec2(clamp(r, 0.0, float(steps)));
}

// The ray span inside the infinite cylinder with the disk dot(x, x) < r2 as its section: o and d are the ray origin and
// direction on the two section axes. A ray almost along the axis gets the whole ray; its samples must test themselves.
vec2 vmDiskSpan(vec2 o, vec2 d, float r2) {
    float a = dot(d, d);
    if (a < 1.0e-8) return vec2(-1.0e20, 1.0e20);
    float b = dot(o, d);
    float disc = b * b - a * (dot(o, o) - r2);
    if (disc <= 0.0) return vec2(1.0, 0.0);
    float s = sqrt(disc);
    return vec2((-b - s) / a, (-b + s) / a);
}

// vmStepRange for a span from vmDiskSpan; none for an empty span.
ivec2 vmSpanSteps(vec2 span, float t0, float dt, float jitter, int steps) {
    if (span.x > span.y) return ivec2(0);
    return vmStepRange(span.x, span.y, t0, dt, jitter, steps);
}

// The most that the samples a march leaves out may change its pixel, on each channel. Small, so a pixel that the
// 0.003 discard test of a pass then drops or keeps moves by less than 1/255 too.
const float VM_SKIP_BUDGET = 0.1 / 255.0;

// Front to back, leaving out a sample changes the pixel by at most through * (emit + absorb * behind): emit is the most light it
// adds before through, absorb its most opacity, behind the most light of all later samples and the background together.
float vmSkipBound(float through, float emit, float absorb, float behind) {
    return through * (emit + absorb * behind);
}

// True, with bound charged to spent, while the samples left out stay inside VM_SKIP_BUDGET.
bool vmSkipWithin(float bound, inout float spent) {
    if (spent + bound >= VM_SKIP_BUDGET) return false;
    spent += bound;
    return true;
}
