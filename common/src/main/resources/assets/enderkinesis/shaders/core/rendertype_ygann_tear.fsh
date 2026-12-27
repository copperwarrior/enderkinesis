#version 150

// Lantern Rise tears; a port of the approved preview (lantern.js LAN_FS styles 1, 5, 7, 9). Additive.

uniform vec4 ColorModulator;
uniform float TearTime;

in vec4 vertexColor;
in vec2 texCoord0;
in vec3 tearData;

out vec4 fragColor;

// Pale pink-white of the crepusculite_block highlights (YgannTearDraw TEAR_CORE).
const vec3 CORE = vec3(0.98, 0.84, 0.86);

float G(float r2, float s) { return exp(-r2 / (s * s)); }

void main() {
    vec2 q = texCoord0;
    float r2 = dot(q, q);
    vec3 c = vertexColor.rgb;
    float seed = vertexColor.a * 7.3;
    float style = tearData.x;
    float par = tearData.y;
    float I = tearData.z;
    float edge = clamp(1.0 - r2, 0.0, 1.0);
    vec3 o = vec3(0.0);
    if (style < 1.5) {
        // Hot core and soft halo; par = core size.
        float core = G(r2, par);
        float halo = G(r2, 0.42) * edge;
        o = I * (c * (1.3 * core + 0.7 * halo) + CORE * 0.55 * core * core);
    } else if (style < 6.0) {
        // Light trail: q.x across, q.y 0 at the head to 1 at the tail.
        float f = exp(-q.x * q.x * 5.0) * pow(max(1.0 - q.y, 0.0), 1.6) * (0.75 + 0.25 * sin(q.y * 26.0 - TearTime * 5.0 + seed * 20.0));
        o = I * c * f * 0.9;
    } else if (style < 8.0) {
        // Reflection streak on the sea.
        float f = exp(-q.x * q.x * 10.0 - q.y * q.y * 1.4) * (0.5 + 0.5 * sin(q.y * 15.0 + TearTime * 4.0 + seed * 20.0));
        o = I * c * f * 0.7;
    } else {
        // Release ring on the water; par = ring radius in uv.
        float r = sqrt(r2);
        float x = (r - par) / 0.07;
        o = I * c * exp(-x * x) * (0.8 + 0.2 * sin(atan(q.y, q.x) * 7.0 + seed * 9.0));
    }
    if (max(o.r, max(o.g, o.b)) < 0.002) {
        discard;
    }
    fragColor = vec4(o * ColorModulator.rgb, 1.0);
}
