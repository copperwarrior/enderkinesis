#version 150

in vec3 Position;
in vec4 Color;
in vec2 UV0;
in ivec2 UV2;

uniform mat4 ModelViewMat;
uniform mat4 ProjMat;

out vec4 vertexColor;
out vec2 texCoord0;
// Style, par, intensity: YgannTearDraw.paint packs them into the UV2 shorts.
out vec3 tearData;

void main() {
    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
    vertexColor = Color;
    texCoord0 = UV0;
    float code = float(UV2.x);
    float style = floor(code / 1000.0 + 0.0005);
    tearData = vec3(style, (code - style * 1000.0) / 999.0, float(UV2.y) / 1000.0);
}
