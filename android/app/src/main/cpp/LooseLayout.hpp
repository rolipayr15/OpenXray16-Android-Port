#pragma once

#include <string>

struct LooseLayout
{
    bool direct = false;
    bool system = false;
    bool soc = false;
    bool cop = false;
    bool cs = false;

    // Input is a lower-case path relative to the installation root.
    void inspect(const std::string& path)
    {
        if (path == "stalker-cop.exe" || path == "stalker_cop.ico")
            cop = true;
        const bool nested = path.rfind("gamedata/", 0) == 0;
        const std::string asset = nested ? path.substr(9) : path;
        if (asset == "configs/system.ltx" || asset == "config/system.ltx")
        {
            if (!system || nested)
            {
                direct = !nested;
                soc = asset == "config/system.ltx";
                system = true;
            }
        }
        if (asset.rfind("levels/zaton/", 0) == 0 || asset.rfind("levels/jupiter/", 0) == 0 ||
            asset.rfind("levels/pripyat/", 0) == 0 || asset.rfind("configs/scripts/zaton/", 0) == 0)
            cop = true;
        if (asset.rfind("levels/marsh/", 0) == 0 || asset.rfind("levels/limansk/", 0) == 0)
            cs = true;
    }
};
