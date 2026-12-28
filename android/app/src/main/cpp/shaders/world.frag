#version 450

layout(location = 0) in vec3 vertexNormal;
layout(location = 1) in vec2 vertexTexcoord;
layout(location = 2) in vec2 vertexLightmapTexcoord;
layout(location = 3) in vec2 vertexDetailTexcoord;
layout(location = 0) out vec4 outputColor;

layout(set = 0, binding = 0) uniform sampler2D baseTexture;
layout(set = 1, binding = 0) uniform sampler2D lightmapTexture;
layout(set = 2, binding = 0) uniform sampler2D hemiTexture;
layout(set = 3, binding = 0) uniform sampler2D detailTexture;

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

vec3 sampleSky(sampler2D atlas)
{
    vec2 faceSize = vec2(textureSize(atlas, 0)) / vec2(3.0, 2.0);
    vec2 uv = clamp(vertexTexcoord, 0.5 / faceSize, 1.0 - 0.5 / faceSize);
    return texture(atlas, (vertexLightmapTexcoord + uv) / vec2(3.0, 2.0)).rgb;
}

void main()
{
    if ((constants.materialFlags & 1024u) != 0u)
    {
        vec3 sun = decodeColumn(constants.lighting[2]).rgb;
        float opacity = 0.36 * smoothstep(0.02, 0.55, max(sun.r, max(sun.g, sun.b)));
        opacity *= 1.0 - smoothstep(17.0, 25.0, 1.0 / gl_FragCoord.w);
        if (opacity < 0.01 || texture(baseTexture, vertexTexcoord).a < 0.18)
            discard;
        outputColor = vec4(0.015, 0.02, 0.035, opacity);
        return;
    }
    if ((constants.materialFlags & 128u) != 0u)
    {
        vec3 sky = mix(sampleSky(baseTexture), sampleSky(lightmapTexture), clamp(constants.detailScale, 0.0, 1.0));
        outputColor = vec4(sky * vertexNormal, 1.0);
        return;
    }
    vec4 ambientAndSunDirectionX = decodeColumn(constants.lighting[0]);
    vec4 hemiAndSunDirectionY = decodeColumn(constants.lighting[1]);
    vec4 sunColorAndDirectionZ = decodeColumn(constants.lighting[2]);
    vec3 n = normalize(vertexNormal);
    vec4 base = texture(baseTexture, vertexTexcoord);
    if ((constants.materialFlags & 8u) != 0u && base.a < 0.18)
        discard;

    if ((constants.materialFlags & 1u) != 0u)
    {
        vec4 lightmap = texture(lightmapTexture, vertexLightmapTexcoord);
        // X-Ray's second lightmap stores baked directional and sky occlusion.
        float sunVisibility = lightmap.a;
        float hemiOcclusion = 1.0;
        if ((constants.materialFlags & 2u) != 0u)
        {
            vec4 mask = texture(hemiTexture, vertexLightmapTexcoord);
            bool shoc = (constants.materialFlags & 512u) != 0u;
            sunVisibility = shoc ? mask.a : mask.g;
            hemiOcclusion = shoc ? dot(mask.rgb, vec3(1.0 / 3.0)) : mask.a;
        }
        vec3 sunDirection = normalize(vec3(ambientAndSunDirectionX.a,
            hemiAndSunDirectionY.a, sunColorAndDirectionZ.a));
        float sunAmount = max(dot(n, -sunDirection), 0.0) * sunVisibility;
        vec3 lighting = ambientAndSunDirectionX.rgb + lightmap.rgb +
            hemiAndSunDirectionY.rgb * hemiOcclusion +
            sunColorAndDirectionZ.rgb * sunAmount;
        outputColor = vec4(base.rgb * lighting * 2.0, base.a);
    }
    else
    {
        vec3 sunDirection = normalize(vec3(ambientAndSunDirectionX.a,
            hemiAndSunDirectionY.a, sunColorAndDirectionZ.a));
        float sunAmount = max(dot(n, -sunDirection), 0.0);
        float hemiAmount = 0.35 + 0.65 * max(n.y, 0.0);
        if ((constants.materialFlags & 256u) != 0u)
        {
            sunAmount *= vertexLightmapTexcoord.x;
            hemiAmount *= vertexLightmapTexcoord.y;
        }
        vec3 lighting = ambientAndSunDirectionX.rgb +
            hemiAndSunDirectionY.rgb * hemiAmount +
            sunColorAndDirectionZ.rgb * sunAmount;
        outputColor = vec4(base.rgb * max(lighting * 2.0, vec3(0.12)), base.a);
    }

    if ((constants.materialFlags & 64u) != 0u)
    {
        vec3 detail = texture(detailTexture, vertexDetailTexcoord).rgb * 2.0;
        float footprint = max(length(dFdx(vertexDetailTexcoord)), length(dFdy(vertexDetailTexcoord)));
        float detailWeight = 1.0 - smoothstep(0.08, 0.35, footprint);
        outputColor.rgb *= mix(vec3(1.0), detail, detailWeight);
    }

    // For X-Ray perspective projections clip.w is forward view distance.
    // The HUD weapon uses its own projection and is drawn after the world.
    if ((constants.materialFlags & 4u) == 0u && constants.fogFar > constants.fogNear)
    {
        vec3 fogColor = vec3(unpackHalf2x16(constants.rotation[0].y).y,
            unpackHalf2x16(constants.rotation[1].y).y, unpackHalf2x16(constants.rotation[2].y).y);
        float fog = clamp((1.0 / gl_FragCoord.w - constants.fogNear) /
            (constants.fogFar - constants.fogNear), 0.0, 1.0);
        outputColor.rgb = mix(outputColor.rgb, fogColor, fog);
    }
}
