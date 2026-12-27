#version 150

in vec3 Position;
in vec4 Color;
in vec2 UV0;
// x: (blocks above the local water line + 64) × 256; y: haze × 10000. See YgannSeaTentacles.
in ivec2 UV2;

uniform mat4 ModelViewMat;
uniform mat4 ProjMat;

out vec4 vertexColor;
out vec2 texCoord0;
out vec2 waterHaze;
// The colour pass must hit the depth of the prepass exactly; the glow pass is a second program.
invariant gl_Position;

void main() {
    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
    vertexColor = Color;
    texCoord0 = UV0;
    waterHaze = vec2(float(UV2.x) / 256.0 - 64.0, float(UV2.y) / 10000.0);
}
