#version 450

layout(location = 0) in vec3 position;
layout(location = 1) in vec3 normal;
layout(location = 2) in vec2 texcoord;
layout(location = 3) in vec2 lightmapTexcoord;

layout(location = 0) out vec3 vertexNormal;
layout(location = 1) out vec2 vertexTexcoord;
layout(location = 2) out vec2 vertexLightmapTexcoord;
layout(location = 3) out vec2 vertexDetailTexcoord;

layout(push_constant) uniform WorldConstants
{
    mat4 worldViewProjection;
    uint materialFlags;
    float detailScale;
    float fogNear;
    float fogFar;
    uvec2 lighting[3];
    uvec2 rotation[3];
} constants;

vec4 decodeColumn(uvec2 packedValue)
{
    return vec4(unpackHalf2x16(packedValue.x), unpackHalf2x16(packedValue.y));
}

void main()
{
    gl_Position = constants.worldViewProjection * vec4(position, 1.0);
    // Android's surface convention reverses X-Ray's vertical screen axis.
    // Horizontal input and UI stay in physical screen coordinates; keeping X
    // unchanged also avoids mirroring the world, minimap and HUD weapon.
    gl_Position.y = -gl_Position.y;
    if ((constants.materialFlags & 128u) != 0u)
        gl_Position.z = 0.5 * gl_Position.w;
    mat3 rotation = mat3(decodeColumn(constants.rotation[0]).xyz,
        decodeColumn(constants.rotation[1]).xyz, decodeColumn(constants.rotation[2]).xyz);
    vertexNormal = rotation * normal;
    vertexTexcoord = texcoord;
    vertexLightmapTexcoord = lightmapTexcoord;
    vertexDetailTexcoord = texcoord * constants.detailScale;
}
