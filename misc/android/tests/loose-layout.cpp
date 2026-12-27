#include "LooseLayout.hpp"
#include <cassert>

int main()
{
    LooseLayout root;
    root.inspect("stalker-cop.exe");
    root.inspect("gamedata/configs/system.ltx");
    assert(root.system && root.cop && !root.direct && !root.soc);

    LooseLayout direct;
    direct.inspect("configs/system.ltx");
    direct.inspect("levels/zaton/level.geom");
    assert(direct.direct && direct.system && direct.cop);

    LooseLayout cs;
    cs.inspect("gamedata/configs/system.ltx");
    cs.inspect("gamedata/levels/marsh/level");
    assert(cs.system && cs.cs && !cs.cop);

    LooseLayout soc;
    soc.inspect("gamedata/config/system.ltx");
    assert(soc.system && soc.soc && !soc.direct);

    LooseLayout archive;
    archive.inspect("resources/resources.db3");
    assert(!archive.system && !archive.direct);
}
