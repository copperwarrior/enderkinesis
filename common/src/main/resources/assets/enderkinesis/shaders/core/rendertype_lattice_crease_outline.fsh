#version 150

uniform sampler2D SceneDepth;
// VS2 ShipGeometryMask: R8 hull coverage in framebuffer pixels.
uniform sampler2D HullMask;
uniform vec2 ScreenSize;
// The projection m00, m11, m22 and m32.
uniform vec4 ProjParams;
// View space to ship space, relative to the PostRenderShipEvent origin.
uniform mat4 ViewToShip;
uniform vec3 UsedPos;
uniform float Seconds;
// Blocks per second of the front: ShipFxCurves.hullFrontSpeed for this ship.
uniform float FrontSpeed;

out vec4 fragColor;

const vec3 PALE = vec3(0.918, 0.863, 1.0);
const vec3 FOAM = vec3(0.30, 1.0, 0.55);

float depthAt(ivec2 p) {
    return texelFetch(SceneDepth, clamp(p, ivec2(0), ivec2(ScreenSize) - 1), 0).r;
}

float hullAt(ivec2 p) {
    return texelFetch(HullMask, clamp(p, ivec2(0), ivec2(ScreenSize) - 1), 0).r;
}

// ShipFxCurves.creaseMeasure: the buffer depth is affine in 1 / view depth, so a plane gives 0.
float crease(float before, float centre, float after, float pixelTan) {
    return abs(before + after - 2.0 * centre) * 2.0 / (max(abs(centre * 2.0 - 1.0 + ProjParams.z), 1.0e-9) * pixelTan);
}

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    if (hullAt(p) < 0.5) discard;
    ivec2 dx = ivec2(1, 0);
    ivec2 dy = ivec2(0, 1);
    float rim = min(min(hullAt(p - dx), hullAt(p + dx)), min(hullAt(p - dy), hullAt(p + dy))) < 0.5 ? 1.0 : 0.0;
    float dc = depthAt(p);
    vec2 pixelTan = 2.0 / (ProjParams.xy * ScreenSize);
    float c = max(crease(depthAt(p - dx), dc, depthAt(p + dx), pixelTan.x), crease(depthAt(p - dy), dc, depthAt(p + dy), pixelTan.y));
    float edge = max(rim, smoothstep(0.8, 1.6, c));
    if (edge < 0.01) discard;

    vec2 ndc = gl_FragCoord.xy / ScreenSize * 2.0 - 1.0;
    float viewZ = -ProjParams.w / (dc * 2.0 - 1.0 + ProjParams.z);
    vec3 view = vec3(ndc.x * -viewZ / ProjParams.x, ndc.y * -viewZ / ProjParams.y, viewZ);
    vec3 ship = (ViewToShip * vec4(view, 1.0)).xyz;

    // ShipFxCurves.hullOutlineAlpha.
    float behind = Seconds * FrontSpeed - distance(ship, UsedPos);
    if (behind < 0.0) discard;
    float head = exp(-(behind / 0.8) * (behind / 0.8));
    float alpha = (1.0 - smoothstep(0.8, 1.7, Seconds)) * (0.75 + 0.25 * head) * edge;
    vec3 colour = mix(PALE, FOAM, head) * alpha;
    if (max(colour.r, max(colour.g, colour.b)) < 0.002) discard;
    fragColor = vec4(colour, 1.0);
}
