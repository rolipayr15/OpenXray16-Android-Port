// From the repository root:
// c++ -std=c++17 -O2 -Isrc -IExternals/gli -IExternals/gli/external misc/android/tests/texture-decode.cpp -o /tmp/check-dxt
#include "Layers/xrRender/AndroidTextureDecode.h"
#include <cstdio>
#include <random>

int main()
{
    std::mt19937 rng(42);
    unsigned cases = 0;
    for (auto format : {gli::FORMAT_RGB_DXT1_UNORM_BLOCK8, gli::FORMAT_RGBA_DXT1_UNORM_BLOCK8,
             gli::FORMAT_RGBA_DXT3_UNORM_BLOCK16, gli::FORMAT_RGBA_DXT5_UNORM_BLOCK16,
             gli::FORMAT_R8_UNORM_PACK8})
    {
        for (auto extent : {gli::texture2d::extent_type(1, 1), {2, 7}, {13, 9}, {256, 128}})
        {
            gli::texture2d source(format, extent);
            for (size_t i = 0; i < source.size(); ++i)
                source.data<unsigned char>()[i] = static_cast<unsigned char>(rng());
            for (size_t base = 0; base < source.levels(); ++base)
            {
                const gli::texture2d view(source, base, source.levels() - 1);
                const auto decoded = AndroidTexture::Decode(view);
                if (decoded.levels() != view.levels())
                    return 1;
                for (size_t level = 0; level < view.levels(); ++level)
                {
                    // GLI's per-texel reader rounds the compressed row pitch down.
                    // Decode a block-aligned reference and compare visible pixels.
                    const auto size = view.extent(level);
                    const auto aligned = gli::is_compressed(format) ?
                        gli::texture2d::extent_type((size.x + 3) & ~3, (size.y + 3) & ~3) : size;
                    gli::texture2d padded(format, aligned, 1);
                    if (padded.size() != view.size(level) || decoded.extent(level) != size)
                        return 1;
                    std::memcpy(padded.data(), view.data(0, 0, level), padded.size());
                    const auto expected = gli::convert(padded, gli::FORMAT_RGBA8_UNORM_PACK8);
                    for (int y = 0; y < size.y; ++y)
                        if (std::memcmp(decoded.data<unsigned char>(0, 0, level) + y * size.x * 4,
                            expected.data<unsigned char>() + y * aligned.x * 4, size.x * 4))
                        {
                            std::fprintf(stderr, "Mismatch: format %d extent %dx%d mip %zu\n",
                                int(format), extent.x, extent.y, base + level);
                            return 1;
                        }
                }
                ++cases;
            }
        }
    }
    std::printf("%u texture views match GLI byte for byte\n", cases);
}
