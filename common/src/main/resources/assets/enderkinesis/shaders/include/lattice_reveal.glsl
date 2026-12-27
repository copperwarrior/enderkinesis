// LatticeRevealCurve.kt has the same math; change them together.
// x: seconds since the assembly reveal began, below 0 when there is none. yz: the noise seed of the ship.
uniform vec3 Reveal;

float lrHash(vec2 cell) {
    uvec2 c = uvec2(ivec2(cell));
    uint h = (c.x * 0x8DA6B343u) ^ (c.y * 0xD8163841u);
    h ^= h >> 15u;
    h *= 0x2C1B3C6Du;
    h ^= h >> 12u;
    h *= 0x297A2D39u;
    h ^= h >> 15u;
    return float(h >> 8u) * (1.0 / 16777216.0);
}

float lrValueNoise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = p - i;
    f = f * f * (3.0 - 2.0 * f);
    float low = mix(lrHash(i), lrHash(i + vec2(1.0, 0.0)), f.x);
    float high = mix(lrHash(i + vec2(0.0, 1.0)), lrHash(i + vec2(1.0, 1.0)), f.x);
    return mix(low, high, f.y);
}

// x: the alpha factor of the sea at a point in zone-local blocks. y: the foam on the young patch edge.
vec2 latticeReveal(vec2 local) {
    float t = Reveal.x;
    if (t < 0.0 || t >= 2.1) return vec2(1.0, 0.0);
    vec2 p = local * 0.12 + Reveal.yz + vec2(t * 0.04, 0.0);
    float n = 0.55 * lrValueNoise(p) + 0.3 * lrValueNoise(p * 2.1 + 7.0) + 0.15 * lrValueNoise(p * 4.3 + 3.0);
    float threshold = mix(1.05, -0.1, smoothstep(0.2, 1.9, t));
    float cover = smoothstep(threshold, threshold + 0.12, n) * smoothstep(0.0, 0.25, t);
    float d = (n - threshold - 0.05) / 0.05;
    float foam = exp(-d * d) * (1.0 - smoothstep(1.7, 2.0, t)) * 0.8;
    return vec2(cover, foam);
}
