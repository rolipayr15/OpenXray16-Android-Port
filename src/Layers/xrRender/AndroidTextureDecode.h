#pragma once
#include <gli/convert.hpp>
#include <gli/texture2d.hpp>
#include <cstring>

namespace AndroidTexture
{
// Decode the palette and alpha table once per DDS block. Both renderers
// consume RGBA8, but only GLES requests the full mip chain.
template <typename Block, auto Decode>
inline void DecodeBlocks(const gli::texture2d& source, gli::texture2d& target)
{
    for (size_t level = 0; level < source.levels(); ++level)
    {
        const int width = source.extent(level).x;
        const int height = source.extent(level).y;
        const auto* input = source.data<unsigned char>(0, 0, level);
        auto* output = target.data<unsigned char>(0, 0, level);
        for (int y = 0; y < height; y += 4)
            for (int x = 0; x < width; x += 4)
            {
                Block block;
                std::memcpy(&block, input, sizeof(block));
                input += sizeof(block);
                const auto decoded = Decode(block);
                for (int row = 0; row < 4 && row + y < height; ++row)
                    for (int col = 0; col < 4 && col + x < width; ++col)
                    {
                        const auto pixel = decoded.Texel[row][col] * 255.f;
                        auto* dst = output + 4 * (size_t(y + row) * width + x + col);
                        for (int channel = 0; channel < 4; ++channel)
                            dst[channel] = static_cast<unsigned char>(pixel[channel]);
                    }
            }
    }
}

inline gli::texture2d Decode(const gli::texture2d& source)
{
    using namespace gli::detail;
    const auto format = source.format();
    if (format != gli::FORMAT_RGB_DXT1_UNORM_BLOCK8 && format != gli::FORMAT_RGBA_DXT1_UNORM_BLOCK8 &&
        format != gli::FORMAT_RGBA_DXT3_UNORM_BLOCK16 && format != gli::FORMAT_RGBA_DXT5_UNORM_BLOCK16)
        return gli::convert(source, gli::FORMAT_RGBA8_UNORM_PACK8);
    gli::texture2d result(gli::FORMAT_RGBA8_UNORM_PACK8, source.extent(), source.levels(), source.swizzles());
    if (format == gli::FORMAT_RGBA_DXT5_UNORM_BLOCK16)
        DecodeBlocks<dxt5_block, decompress_dxt5_block>(source, result);
    else if (format == gli::FORMAT_RGBA_DXT3_UNORM_BLOCK16)
        DecodeBlocks<dxt3_block, decompress_dxt3_block>(source, result);
    else
        DecodeBlocks<dxt1_block, decompress_dxt1_block>(source, result);
    return result;
}
}
