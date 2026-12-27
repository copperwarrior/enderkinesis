// Empty-space bricks of a BrickDistanceGrid, in the grid units of its owner (the grid corner at the origin).
// Each texel: the Chebyshev distance, in bricks, to the nearest marked brick.
uniform sampler3D VmBricks;
uniform vec3 VmBrickCount;
uniform float VmBrickSize;

// Ray length from p (inv = 1 / direction, no zero part: vmSafeInv) to the edge of the unmarked bricks around it,
// less reach on each axis: the farthest the field reads from its sample. Above 0, the ray to there is empty.
float vmBrickRoom(vec3 p, vec3 inv, float reach) {
    ivec3 b = clamp(ivec3(floor(p / VmBrickSize)), ivec3(0), ivec3(VmBrickCount) - 1);
    float d = floor(texelFetch(VmBricks, b, 0).r * 255.0 + 0.5);
    if (d < 1.0) return -1.0;
    vec3 lo = (vec3(b) - (d - 1.0)) * VmBrickSize + reach;
    vec3 hi = (vec3(b) + d) * VmBrickSize - reach;
    if (any(lessThan(p, lo)) || any(greaterThanEqual(p, hi))) return -1.0;
    vec3 exits = (mix(lo, hi, greaterThan(inv, vec3(0.0))) - p) * inv;
    return min(min(exits.x, exits.y), exits.z);
}

// Steps of length dt to the first sample at or past room; at least one, so a march always moves on.
int vmSkipSteps(float room, float dt) {
    return int(max(1.0, ceil(room / dt)));
}
