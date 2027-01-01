package com.autobuild;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

/** Gọi Litematica bằng reflection để không phụ thuộc phiên bản lúc build. */
final class Litematica {
    record Box(BlockPos min, BlockPos max) {}

    static Level world() throws Exception {
        return (Level) Class.forName("fi.dy.masa.litematica.world.SchematicWorldHandler")
            .getMethod("getSchematicWorld").invoke(null);
    }

    static List<Box> selectedBoxes() throws Exception {
        Object manager = Class.forName("fi.dy.masa.litematica.data.DataManager")
            .getMethod("getSchematicPlacementManager").invoke(null);
        Object placement = call(manager, "getSelectedSchematicPlacement");
        List<Box> out = new ArrayList<>();
        if (placement == null) return out;
        for (var m : placement.getClass().getMethods()) {
            if (!m.getName().equals("getSubRegionBoxes") || m.getParameterCount() != 1) continue;
            Object enabled = null;
            for (Object e : m.getParameterTypes()[0].getEnumConstants()) {
                if (((Enum<?>) e).name().equals("PLACEMENT_ENABLED")) enabled = e;
            }
            for (Object box : ((Map<?, ?>) m.invoke(placement, enabled)).values()) {
                BlockPos a = (BlockPos) call(box, "getPos1");
                BlockPos b = (BlockPos) call(box, "getPos2");
                out.add(new Box(BlockPos.min(a, b), BlockPos.max(a, b)));
            }
        }
        return out;
    }

    private static Object call(Object o, String name) throws Exception {
        return o.getClass().getMethod(name).invoke(o);
    }
}
