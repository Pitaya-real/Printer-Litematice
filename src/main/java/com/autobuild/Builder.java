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
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

final class Builder {
    // Thuộc tính do game tự tính, không quyết định được lúc đặt
    private static final Set<String> IGNORE = Set.of("powered", "waterlogged", "lit", "extended", "triggered",
        "enabled", "locked", "north", "south", "east", "west", "up", "down", "shape", "power", "distance",
        "persistent", "age", "open", "delay", "mode", "note", "instrument", "in_wall", "snowy", "occupied");
    private static final List<Item> SCAFFOLD = List.of(Items.DIRT, Items.COBBLESTONE, Items.NETHERRACK);

    private record Plan(BlockHitResult hit, float yaw, float pitch) {
        boolean same(Plan o) {
            return yaw == o.yaw && pitch == o.pitch && hit.getBlockPos().equals(o.hit.getBlockPos())
                && hit.getDirection() == o.hit.getDirection() && hit.getLocation().equals(o.hit.getLocation());
        }
    }

    private final Minecraft mc = Minecraft.getInstance();
    private final Set<BlockPos> temps = new HashSet<>(), mine = new HashSet<>(), skipped = new HashSet<>(), later = new HashSet<>();
    private final Map<BlockPos, Integer> tries = new HashMap<>();
    private List<Litematica.Box> boxes;
    private Level schem, world;
    private boolean running, allowBreak = true, cleaning, held;
    private int y, maxY, wait, jobTicks;
    private BlockPos job, pillar;
    private Plan pending;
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
        if (wait > 0) { wait--; return; }
        LocalPlayer p = mc.player;

        if (pillar != null) { pillarTick(p); return; }
        if (job == null || done(job)) { job = nextJob(p); jobTicks = 0; pending = null; }
        if (job == null) return;
        if (++jobTicks > 200) { later.add(job); job = null; return; }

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
        Plan plan = plan(p, job, want);
        if (plan == null) { approach(p, job); return; }

        press(mc.options.keyShift);
        p.setYRot(plan.yaw); p.setXRot(plan.pitch);
        // Chờ 1 tick để server nhận hướng nhìn rồi mới đặt
        if (pending == null || !pending.same(plan)) { pending = plan; return; }
        int n = tries.merge(job.immutable(), 1, Integer::sum);
        if (n > 4) { stop("place_failed", job.toShortString()); return; }
        if (mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, plan.hit).consumesAction()) {
            p.swing(InteractionHand.MAIN_HAND);
            mine.add(job);
        }
        pending = null;
        wait = 4;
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

    private Plan plan(LocalPlayer p, BlockPos pos, BlockState want) {
        float oldYaw = p.getYRot(), oldPitch = p.getXRot();
        ItemStack stack = p.getMainHandItem();
        BlockState have = world.getBlockState(pos);
        boolean merge = slabMerge(want, have);
        try {
            for (Direction d : Direction.values()) {
                BlockPos n = merge ? pos : pos.relative(d);
                if (!merge && world.getBlockState(n).canBeReplaced()) continue;
                Direction face = d.getOpposite();
                for (double dy : new double[]{-0.25, 0.25}) {
                    Vec3 v = Vec3.atCenterOf(n).add(face.getStepX() * 0.5,
                        face.getStepY() * 0.5 + (face.getAxis().isHorizontal() ? dy : 0), face.getStepZ() * 0.5);
                    if (p.getEyePosition().distanceTo(v) > p.blockInteractionRange()) continue;
                    BlockHitResult hit = new BlockHitResult(v, face, n, false);
                    for (int i = 0; i < 16; i++) {
                        for (float pitch : new float[]{0, 70, -70}) {
                            float yaw = i * 22.5f;
                            p.setYRot(yaw); p.setXRot(pitch);
                            var ctx = new BlockPlaceContext(p, InteractionHand.MAIN_HAND, stack, hit);
                            if (!ctx.getClickedPos().equals(pos)) continue;
                            BlockState result = want.getBlock().getStateForPlacement(ctx);
                            if (result != null && result.canSurvive(world, pos) && (merge ? result.toString().contains("type=double") : matches(want, result)))
                                return new Plan(hit, yaw, pitch);
                        }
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
        mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, new BlockHitResult(v, Direction.UP, pos, false));
        wait = 6;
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
        p.setYRot((float) Math.toDegrees(Math.atan2(-dx, dz)));
        p.setXRot(20);
        if (flat < 1.5) return;
        BlockPos ahead = BlockPos.containing(p.getX() + dx / flat, p.getY(), p.getZ() + dz / flat);
        boolean safe = false;
        for (int i = 0; i <= 3; i++) if (!world.getBlockState(ahead.below(i)).getCollisionShape(world, ahead.below(i)).isEmpty()) safe = true;
        if (!safe) return; // tránh rơi cao
        press(mc.options.keyUp);
        if (p.horizontalCollision && p.onGround()) press(mc.options.keyJump);
    }

    private void pillarTick(LocalPlayer p) {
        if (++jobTicks > 200 || !select(p, s -> SCAFFOLD.contains(s.getItem()))) { pillar = null; return; }
        p.setXRot(90);
        press(mc.options.keyJump);
        if (p.getY() < pillar.getY() + 1.05) return;
        BlockPos base = pillar.below();
        Vec3 top = Vec3.atCenterOf(base).add(0, 0.5, 0);
        if (mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, new BlockHitResult(top, Direction.UP, base, false)).consumesAction()) {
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
