package com.autobuild;

import java.util.*;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.*;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

final class Builder {
    // Thuộc tính do game tự tính, không quyết định được lúc đặt
    private static final Set<String> IGNORE = Set.of("powered", "waterlogged", "lit", "extended", "triggered",
        "enabled", "locked", "north", "south", "east", "west", "up", "down", "shape", "power", "distance",
        "persistent", "age", "open", "delay", "mode", "note", "instrument", "in_wall", "snowy", "occupied");
    private static final List<Item> SCAFFOLD = List.of(Items.DIRT, Items.COBBLESTONE, Items.NETHERRACK);

    private static final int PLACE_DELAY = 10; // 10 tick = 0,5 giây mỗi block
    private record Plan(BlockHitResult hit, float yaw, float pitch) {}

    private final Minecraft mc = Minecraft.getInstance();
    private final Set<BlockPos> temps = new HashSet<>(), mine = new HashSet<>(), skipped = new HashSet<>(), later = new HashSet<>();
    private final Map<BlockPos, Integer> tries = new HashMap<>();
    private List<Litematica.Box> boxes;
    private Level schem, world;
    private boolean running, allowBreak = true, cleaning, held;
    private int y, maxY, wait, jobTicks;
    private BlockPos job, pillar;
    private Plan pending;
    private BlockPos stand, clicking;
    private String lastMsg = "";

    void start() {
        try {
            schem = Litematica.world();
            boxes = Litematica.selectedBoxes();
        } catch (Exception e) {
            say("read_error", e.toString());
            return;
        }
        if (schem == null || boxes.isEmpty()) { say("no_placement"); return; }
        world = mc.level;
        y = boxes.stream().mapToInt(b -> b.min().getY()).min().getAsInt();
        maxY = boxes.stream().mapToInt(b -> b.max().getY()).max().getAsInt();
        skipped.clear(); later.clear(); tries.clear();
        job = null; pending = null; pillar = null; cleaning = false; running = true;
        say("start", y, maxY);
    }

    void stop(String key, Object... args) {
        running = false;
        release();
        say(key, args);
    }

    void toggleBreak() {
        allowBreak = !allowBreak;
        say(allowBreak ? "break_on" : "break_off");
    }

    void skipLayer() {
        if (!running) return;
        say("skip", y);
        y++; job = null; later.clear(); skipped.clear();
    }

    private void say(String key, Object... args) {
        String id = key + Arrays.toString(args);
        if (mc.player != null && !id.equals(lastMsg)) {
            mc.player.displayClientMessage(Component.translatable("litematic_autobuild.prefix")
                .append(Component.translatable("litematic_autobuild." + key, args)), false);
        }
        lastMsg = id;
    }

    // Chỉ nhả phím do mod bấm, để lúc mod đang chờ bạn vẫn tự đi được
    private void release() {
        if (!held) return;
        var o = mc.options;
        o.keyUp.setDown(false); o.keyDown.setDown(false); o.keyJump.setDown(false);
        o.keyShift.setDown(false); o.keyAttack.setDown(false);
        held = false;
    }

    private void press(KeyMapping key) {
        key.setDown(true);
        held = true;
    }

    void tick() {
        if (!running) return;
        if (mc.level != world || mc.player == null) { running = false; release(); return; }
        if (mc.screen != null) { release(); return; }
        release();
        LocalPlayer p = mc.player;
        if (wait > 0) {
            wait--;
            // Giữ Shift khi đang chờ để không đứng dậy giữa chừng hoặc rơi
            if (clicking == null || high(p)) press(mc.options.keyShift);
            return;
        }

        if (pillar != null) { pillarTick(p); return; }
        if (job == null || done(job)) { job = nextJob(p); jobTicks = 0; pending = null; stand = null; clicking = null; }
        if (job == null) return;
        if (++jobTicks > 400) {
            say("cant_place", job.toShortString());
            later.add(job); job = null; return;
        }

        BlockState have = world.getBlockState(job);
        BlockState want = cleaning ? Blocks.AIR.defaultBlockState() : schem.getBlockState(job);

        if (!have.canBeReplaced() && !matches(want, have)) {
            if (have.getBlock() == want.getBlock() && adjustable(want, have)) { click(p, job); return; }
            if (!slabMerge(want, have)) { breakBlock(p, job, have); return; }
        }
        if (matches(want, have)) {
            if (adjustable(want, have)) click(p, job);
            return;
        }

        Item item = want.getBlock().asItem();
        if (!select(p, s -> s.is(item))) { job = null; return; }
        if (!world.isUnobstructed(want, job, CollisionContext.empty())) {
            // Bản thân đang đứng vào chỗ cần đặt: lùi ra
            look(p, Vec3.atCenterOf(job));
            press(mc.options.keyDown);
            return;
        }
        // Cúi trước rồi mới tính, vì tầm mắt thấp hơn khi cúi
        press(mc.options.keyShift);
        if (!p.isCrouching()) return;
        boolean merge = slabMerge(want, have);

        if (pending != null) {
            // Chỉ đặt khi tâm ngắm thật sự trúng đúng mặt block
            p.setYRot(pending.yaw); p.setXRot(pending.pitch);
            BlockHitResult seen = crosshair(p);
            Plan plan = pending;
            pending = null;
            if (seen == null || !seen.getBlockPos().equals(plan.hit.getBlockPos())
                || seen.getDirection() != plan.hit.getDirection() || !gives(p, seen, job, want, merge)) return;
            int n = tries.merge(job.immutable(), 1, Integer::sum);
            if (n > 4) { stop("place_failed", job.toShortString()); return; }
            if (mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, seen).consumesAction()) {
                p.swing(InteractionHand.MAIN_HAND);
                mine.add(job);
            }
            wait = PLACE_DELAY;
            return;
        }

        Plan plan = plan(p, job, want, p.getEyePosition());
        if (plan != null) {
            p.setYRot(plan.yaw); p.setXRot(plan.pitch);
            pending = plan;
            wait = 2;
            return;
        }
        // Chưa đặt được từ chỗ này: tìm chỗ đứng cho đúng hướng nhìn
        if (stand == null) stand = findStand(p, job, want);
        if (stand == null) { approach(p, job); return; }
        Vec3 to = Vec3.atBottomCenterOf(stand);
        if (Math.hypot(to.x - p.getX(), to.z - p.getZ()) > 0.25) walk(p, to);
        else stand = null;
    }

    private BlockPos findStand(LocalPlayer p, BlockPos pos, BlockState want) {
        BlockPos best = null;
        int floor = p.blockPosition().getY();
        for (int dx = -4; dx <= 4; dx++) {
            for (int dz = -4; dz <= 4; dz++) {
                BlockPos feet = new BlockPos(pos.getX() + dx, floor, pos.getZ() + dz);
                if (feet.equals(pos) || feet.above().equals(pos)) continue;
                if (empty(feet.below()) || !empty(feet) || !empty(feet.above())) continue;
                if (best != null && p.distanceToSqr(Vec3.atBottomCenterOf(feet)) >= p.distanceToSqr(Vec3.atBottomCenterOf(best))) continue;
                if (plan(p, pos, want, Vec3.atBottomCenterOf(feet).add(0, 1.27, 0)) != null) best = feet;
            }
        }
        return best;
    }

    private boolean empty(BlockPos pos) {
        return world.getBlockState(pos).getCollisionShape(world, pos).isEmpty();
    }

    private BlockHitResult ray(LocalPlayer p, Vec3 from, Vec3 to) {
        BlockHitResult h = world.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
        return h.getType() == HitResult.Type.BLOCK ? h : null;
    }

    private BlockHitResult crosshair(LocalPlayer p) {
        Vec3 eye = p.getEyePosition();
        Vec3 look = Vec3.directionFromRotation(p.getXRot(), p.getYRot());
        return ray(p, eye, eye.add(look.scale(p.blockInteractionRange())));
    }

    /** Đặt với góc nhìn hiện tại có ra đúng block và đúng hướng không. */
    private boolean gives(LocalPlayer p, BlockHitResult hit, BlockPos pos, BlockState want, boolean merge) {
        var ctx = new BlockPlaceContext(p, InteractionHand.MAIN_HAND, p.getMainHandItem(), hit);
        if (!ctx.getClickedPos().equals(pos)) return false;
        BlockState result = want.getBlock().getStateForPlacement(ctx);
        return result != null && result.canSurvive(world, pos)
            && (merge ? result.toString().contains("type=double") : matches(want, result));
    }

    private boolean ignoredCell(BlockState want) {
        Block b = want.getBlock();
        if (b instanceof LiquidBlock || (!want.isAir() && b.asItem() == Items.AIR)) return true;
        for (Property<?> pr : want.getProperties()) {
            String v = want.getValue(pr).toString().toLowerCase(Locale.ROOT);
            if (pr.getName().equals("half") && v.equals("upper")) return true;
            if (pr.getName().equals("part") && v.equals("head")) return true;
        }
        return false;
    }

    private boolean matches(BlockState want, BlockState have) {
        if (want.isAir()) return have.isAir() || have.getBlock() instanceof LiquidBlock;
        if (want.getBlock() != have.getBlock()) return false;
        for (Property<?> pr : want.getProperties()) {
            String n = pr.getName();
            if (IGNORE.contains(n) || (n.equals("type") && want.getBlock() instanceof ChestBlock)) continue;
            if (!want.getValue(pr).equals(have.getValue(pr))) return false;
        }
        return true;
    }

    /** Repeater, comparator, cần gạt, cửa gỗ: chỉnh bằng chuột phải. */
    private boolean adjustable(BlockState want, BlockState have) {
        Block b = want.getBlock();
        if (b != have.getBlock()) return false;
        for (Property<?> pr : want.getProperties()) {
            String n = pr.getName();
            boolean clickable = (b instanceof RepeaterBlock && n.equals("delay"))
                || (b instanceof ComparatorBlock && n.equals("mode"))
                || (b instanceof LeverBlock && n.equals("powered"))
                || ((b instanceof DoorBlock || b instanceof TrapDoorBlock || b instanceof FenceGateBlock)
                    && n.equals("open") && b != Blocks.IRON_DOOR && b != Blocks.IRON_TRAPDOOR);
            if (clickable && !want.getValue(pr).equals(have.getValue(pr))) return true;
        }
        return false;
    }

    private boolean slabMerge(BlockState want, BlockState have) {
        return want.getBlock() instanceof SlabBlock && have.getBlock() == want.getBlock()
            && want.toString().contains("type=double");
    }

    private boolean done(BlockPos pos) {
        BlockState have = world.getBlockState(pos);
        if (cleaning) return have.isAir();
        if (!schem.getChunkSource().hasChunk(pos.getX() >> 4, pos.getZ() >> 4)) return false;
        BlockState want = schem.getBlockState(pos);
        if (ignoredCell(want) || skipped.contains(pos)) return true;
        if (want.isAir() && (!allowBreak || temps.contains(pos))) return true;
        return matches(want, have) && !adjustable(want, have);
    }

    private BlockPos nextJob(LocalPlayer p) {
        if (cleaning) {
            temps.removeIf(t -> world.getBlockState(t).isAir());
            if (temps.isEmpty()) { stop("done"); return null; }
            return temps.stream().max(Comparator.comparingInt(BlockPos::getY)).get();
        }
        while (y <= maxY) {
            BlockPos best = null, far = null;
            double bestScore = Double.MAX_VALUE;
            boolean left = false;
            Set<String> missing = new TreeSet<>();
            for (var box : boxes) {
                if (y < box.min().getY() || y > box.max().getY()) continue;
                for (BlockPos pos : BlockPos.betweenClosed(box.min().getX(), y, box.min().getZ(), box.max().getX(), y, box.max().getZ())) {
                    if (done(pos)) continue;
                    left = true;
                    if (later.contains(pos)) continue;
                    if (!schem.getChunkSource().hasChunk(pos.getX() >> 4, pos.getZ() >> 4)) { far = pos.immutable(); continue; }
                    BlockState want = schem.getBlockState(pos), have = world.getBlockState(pos);
                    boolean needItem = !want.isAir() && (have.canBeReplaced() || slabMerge(want, have));
                    if (needItem && find(p, s -> s.is(want.getBlock().asItem())) < 0) {
                        missing.add(want.getBlock().getName().getString());
                        continue;
                    }
                    double score = p.distanceToSqr(Vec3.atCenterOf(pos));
                    // Block đặc đặt trước, redstone/đuốc đặt sau
                    if (!want.isAir() && want.getCollisionShape(schem, pos).isEmpty()) score += 10000;
                    if (score < bestScore) { bestScore = score; best = pos.immutable(); }
                }
            }
            if (best != null) return best;
            if (far != null) { approach(p, far); return null; }
            if (!left) { say("layer_done", y); y++; later.clear(); tries.clear(); continue; }
            if (!missing.isEmpty()) say("missing", y, String.join(", ", missing));
            else say("stuck", y);
            later.clear();
            wait = 40;
            return null;
        }
        cleaning = true;
        return null;
    }

    private Plan plan(LocalPlayer p, BlockPos pos, BlockState want, Vec3 eye) {
        float oldYaw = p.getYRot(), oldPitch = p.getXRot();
        boolean merge = slabMerge(want, world.getBlockState(pos));
        double[] spots = {0, -0.35, 0.35};
        try {
            for (Direction d : Direction.values()) {
                BlockPos n = merge ? pos : pos.relative(d);
                BlockState support = world.getBlockState(n);
                if (!merge && support.canBeReplaced()) continue;
                var shape = support.getShape(world, n);
                if (shape.isEmpty()) continue;
                AABB box = shape.bounds().move(n);
                Direction face = d.getOpposite();
                Direction.Axis axis = face.getAxis();
                for (double a : spots) {
                    for (double b : spots) {
                        double x = axis == Direction.Axis.X ? face.getStepX() * 0.49 : a;
                        double y2 = axis == Direction.Axis.Y ? face.getStepY() * 0.49 : (axis == Direction.Axis.X ? a : b);
                        double z = axis == Direction.Axis.Z ? face.getStepZ() * 0.49 : b;
                        Vec3 point = box.getCenter().add(x * box.getXsize(), y2 * box.getYsize(), z * box.getZsize());
                        Vec3 dir = point.subtract(eye).normalize();
                        BlockHitResult hit = ray(p, eye, eye.add(dir.scale(p.blockInteractionRange())));
                        if (hit == null || !hit.getBlockPos().equals(n) || hit.getDirection() != face) continue;
                        float yaw = (float) Math.toDegrees(Math.atan2(-dir.x, dir.z));
                        float pitch = (float) -Math.toDegrees(Math.asin(dir.y));
                        p.setYRot(yaw); p.setXRot(pitch);
                        if (gives(p, hit, pos, want, merge)) return new Plan(hit, yaw, pitch);
                    }
                }
            }
            return null;
        } finally {
            p.setYRot(oldYaw); p.setXRot(oldPitch);
        }
    }

    private void click(LocalPlayer p, BlockPos pos) {
        Vec3 v = Vec3.atCenterOf(pos);
        if (p.getEyePosition().distanceTo(v) > p.blockInteractionRange()) { approach(p, pos); return; }
        look(p, v);
        if (p.isShiftKeyDown()) return;
        if (!pos.equals(clicking)) { clicking = pos.immutable(); wait = 2; return; }
        BlockHitResult seen = crosshair(p);
        if (seen == null || !seen.getBlockPos().equals(pos)) { approach(p, pos); return; }
        mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, seen);
        wait = PLACE_DELAY;
    }

    private void breakBlock(LocalPlayer p, BlockPos pos, BlockState have) {
        boolean container = have.hasBlockEntity() && !mine.contains(pos);
        if (!allowBreak || container || have.getDestroySpeed(world, pos) < 0) {
            say("no_break", pos.toShortString());
            skipped.add(pos.immutable());
            job = null;
            return;
        }
        int best = p.getInventory().getSelectedSlot();
        for (int i = 0; i < 9; i++) {
            if (p.getInventory().getItem(i).getDestroySpeed(have) > p.getInventory().getItem(best).getDestroySpeed(have)) best = i;
        }
        p.getInventory().setSelectedSlot(best);
        Vec3 v = Vec3.atCenterOf(pos);
        if (p.getEyePosition().distanceTo(v) > p.blockInteractionRange()) { approach(p, pos); return; }
        look(p, v);
        // Chỉ giữ chuột trái khi tâm ngắm đúng block cần phá
        if (mc.hitResult instanceof BlockHitResult h && h.getBlockPos().equals(pos)) press(mc.options.keyAttack);
        else approach(p, pos);
    }

    private void look(LocalPlayer p, Vec3 v) {
        Vec3 d = v.subtract(p.getEyePosition());
        p.setYRot((float) Math.toDegrees(Math.atan2(-d.x, d.z)));
        p.setXRot((float) -Math.toDegrees(Math.atan2(d.y, Math.hypot(d.x, d.z))));
    }

    /** Đi thẳng tới mục tiêu, nhảy qua bậc, bắc cột khi mục tiêu ở cao. */
    private void approach(LocalPlayer p, BlockPos pos) {
        Vec3 c = Vec3.atCenterOf(pos);
        double dx = c.x - p.getX(), dz = c.z - p.getZ(), flat = Math.hypot(dx, dz);
        if (flat < 2.5 && c.y > p.getEyeY() + 2 && p.onGround()) {
            if (select(p, s -> SCAFFOLD.contains(s.getItem()))) pillar = p.blockPosition();
            else say("need_scaffold");
            return;
        }
        BlockPos below = p.blockPosition().below();
        if (flat < 3 && c.y < p.getY() - 2 && temps.contains(below)) {
            look(p, Vec3.atCenterOf(below));
            press(mc.options.keyAttack);
            return;
        }
        if (flat >= 1.5) walk(p, c);
    }

    private void walk(LocalPlayer p, Vec3 c) {
        double dx = c.x - p.getX(), dz = c.z - p.getZ(), flat = Math.hypot(dx, dz);
        p.setYRot((float) Math.toDegrees(Math.atan2(-dx, dz)));
        p.setXRot(20);
        if (high(p)) press(mc.options.keyShift); // giữ Shift để không rơi
        BlockPos ahead = BlockPos.containing(p.getX() + dx / flat, p.getY(), p.getZ() + dz / flat);
        boolean safe = false;
        for (int i = 0; i <= 3; i++) if (!empty(ahead.below(i))) safe = true;
        if (!safe && !p.isCrouching()) return;
        press(mc.options.keyUp);
        if (p.horizontalCollision && p.onGround()) press(mc.options.keyJump);
    }

    /** Quanh chân có chỗ hụt sâu từ 2 block. */
    private boolean high(LocalPlayer p) {
        BlockPos feet = p.blockPosition();
        for (int dx = -1; dx <= 1; dx++)
            for (int dz = -1; dz <= 1; dz++)
                if (empty(feet.offset(dx, -1, dz)) && empty(feet.offset(dx, -2, dz))) return true;
        return false;
    }

    private void pillarTick(LocalPlayer p) {
        if (++jobTicks > 400 || !select(p, s -> SCAFFOLD.contains(s.getItem()))) { pillar = null; return; }
        look(p, Vec3.atCenterOf(pillar.below()).add(0, 0.5, 0));
        press(mc.options.keyJump);
        if (high(p)) press(mc.options.keyShift);
        if (p.getY() < pillar.getY() + 1.05) return;
        BlockPos base = pillar.below();
        BlockHitResult seen = crosshair(p);
        if (seen == null || !seen.getBlockPos().equals(base) || seen.getDirection() != Direction.UP) return;
        if (mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, seen).consumesAction()) {
            temps.add(pillar);
            mine.add(pillar);
        }
        pillar = null;
        wait = 8;
    }

    private int find(LocalPlayer p, java.util.function.Predicate<ItemStack> test) {
        for (int i = 0; i < 36; i++) if (test.test(p.getInventory().getItem(i))) return i;
        return -1;
    }

    private boolean select(LocalPlayer p, java.util.function.Predicate<ItemStack> test) {
        int i = find(p, test);
        if (i < 0) return false;
        if (i < 9) p.getInventory().setSelectedSlot(i);
        else {
            // Đổi từ túi đồ xuống ô hotbar thứ 9
            mc.gameMode.handleInventoryMouseClick(p.inventoryMenu.containerId, i, 8, ClickType.SWAP, p);
            p.getInventory().setSelectedSlot(8);
        }
        return true;
    }
}
