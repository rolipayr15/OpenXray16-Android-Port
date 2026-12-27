#pragma once
#include <cstdint>
#include <vector>
#include <string>

// An immutable index for the current Android game session, set before Core.Initialize.
struct AndroidLooseAsset
{
    std::string name;
    std::string document;
    std::uint32_t size;
    long long modified;
};

bool AndroidLoadAssetIndex(const char* profile);
const std::vector<AndroidLooseAsset>& AndroidAssetIndex();
bool AndroidFetchAsset(std::uint32_t oneBasedIndex);
