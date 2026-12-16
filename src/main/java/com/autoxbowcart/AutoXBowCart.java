package com.autoxbowcart;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.HashSet;
import java.util.Set;

public class AutoXBowCart implements ClientModInitializer {

    private static final Minecraft MC = Minecraft.getInstance();
    private static final Set<String> FRIENDS = new HashSet<>();

    private static double RANGE = 5.0;
    private static long BASE_DELAY_MS = 150;
    private static float SPEED_MULTIPLIER = 1.0f;
    private static int MAX_FAILS = 5;
    private static boolean DEBUG_MODE = false;
    private static boolean ONE_CLICK_MODE = false;
    private static boolean SAFE_MODE = false;

    private static KeyMapping toggleKey;
    private static KeyMapping oneClickKey;
    private static KeyMapping.Category CATEGORY;

    private static boolean enabled = false;
    private static long lastAttack = 0;
    private static int failCount = 0;
    private static String waitingForKey = null;
    private static int waitingKeyCode = -1;

    @Override
    public void onInitializeClient() {
        CATEGORY = KeyMapping.Category.register(
                net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("autoxbowcart", "main")
        );

        toggleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autoxbowcart.toggle",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_V,
                CATEGORY
        ));

        oneClickKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autoxbowcart.oneclick",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_B,
                CATEGORY
        ));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player == null || client.level == null) return;

            // 按键重绑定（SDL 轮询方式）
            if (waitingForKey != null) {
                if (InputConstants.isKeyDown(client.getWindow().getWindow(), InputConstants.KEY_ESCAPE)) {
                    waitingForKey = null;
                    client.player.sendSystemMessage(Component.literal("§cRebinding cancelled"));
                    MC.execute(() -> MC.setScreen(new AXCSettingsScreen()));
                    return;
                }

                for (int key = 0; key <= InputConstants.KEY_LAST; key++) {
                    if (InputConstants.isKeyDown(client.getWindow().getWindow(), key)) {
                        if (waitingForKey.equals("toggle")) {
                            toggleKey.setKey(InputConstants.Type.KEYBOARD.create(key));
                        } else if (waitingForKey.equals("oneclick")) {
                            oneClickKey.setKey(InputConstants.Type.KEYBOARD.create(key));
                        }
                        waitingForKey = null;
                        client.player.sendSystemMessage(Component.literal("§aKey bound successfully"));
                        MC.execute(() -> MC.setScreen(new AXCSettingsScreen()));
                        break;
                    }
                }
            }

            // One-Click
            while (oneClickKey.consumeClick()) {
                if (!ONE_CLICK_MODE) {
                    sendMsg(client.player, "§cOne-Click Mode is OFF");
                } else {
                    BlockPos targetBlock = getBlockFromCrosshair(client.player);
                    if (targetBlock == null) {
                        sendMsg(client.player, "§cNo block in crosshair");
                    } else if (!isValidTarget(client.player, targetBlock)) {
                        sendMsg(client.player, "§cToo far or invalid block (max 5 blocks)");
                    } else {
                        LocalPlayer p = client.player;
                        ClientLevel w = client.level;
                        new Thread(() -> executeSequence(p, w, targetBlock)).start();
                    }
                }
            }

            // Auto toggle
            while (toggleKey.consumeClick()) {
                enabled = !enabled;
                failCount = 0;
                sendMsg(client.player, enabled ? "§aENABLED" : "§cDISABLED");
            }

            if (!enabled) return;

            long cooldown = (long) (BASE_DELAY_MS / SPEED_MULTIPLIER);
            if (System.currentTimeMillis() - lastAttack < cooldown) return;

            if (failCount >= MAX_FAILS) {
                enabled = false;
                sendMsg(client.player, "§4Auto-disabled: " + MAX_FAILS + " failures");
                return;
            }

            Player target = findNearestPlayer(client.player, client.level);
            if (target != null) {
                BlockPos railPos = calcRailPos(client.player, client.level, target);
                if (railPos != null) {
                    LocalPlayer p = client.player;
                    ClientLevel w = client.level;
                    new Thread(() -> executeSequence(p, w, railPos)).start();
                }
            }
        });

        registerCommands();
    }

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommands.literal("axc")
                    .then(ClientCommands.literal("settings")
                            .executes(ctx -> {
                                MC.execute(() -> MC.setScreen(new AXCSettingsScreen()));
                                return 1;
                            }))
                    .then(ClientCommands.literal("toggle")
                            .executes(ctx -> {
                                enabled = !enabled;
                                failCount = 0;
                                sendMsg(MC.player, enabled ? "§aENABLED" : "§cDISABLED");
                                return 1;
                            }))
                    .then(ClientCommands.literal("reset")
                            .executes(ctx -> {
                                resetAllSettings();
                                sendMsg(MC.player, "§eSettings reset");
                                return 1;
                            }))
                    .then(ClientCommands.literal("friends")
                            .then(ClientCommands.literal("add")
                                    .then(ClientCommands.argument("name", com.mojang.brigadier.arguments.StringArgumentType.word())
                                            .executes(ctx -> {
                                                String name = com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "name");
                                                FRIENDS.add(name.toLowerCase());
                                                sendMsg(MC.player, "§aFriend added: " + name);
                                                return 1;
                                            })))
                            .then(ClientCommands.literal("remove")
                                    .then(ClientCommands.argument("name", com.mojang.brigadier.arguments.StringArgumentType.word())
                                            .executes(ctx -> {
                                                String name = com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "name");
                                                FRIENDS.remove(name.toLowerCase());
                                                sendMsg(MC.player, "§cFriend removed: " + name);
                                                return 1;
                                            })))
                            .then(ClientCommands.literal("list")
                                    .executes(ctx -> {
                                        if (FRIENDS.isEmpty()) {
                                            sendMsg(MC.player, "§7No friends");
                                        } else {
                                            sendMsg(MC.player, "§aFriends: " + String.join(", ", FRIENDS));
                                        }
                                        return 1;
                                    })))
            );
        });
    }

    private boolean isValidTarget(LocalPlayer p, BlockPos targetBlock) {
        if (MC.level == null) {
            sendMsg(p, "§cWorld is null");
            return false;
        }

        Vec3 playerPos = Vec3.atCenterOf(p.blockPosition());
        Vec3 targetPos = Vec3.atCenterOf(targetBlock);
        double dist = playerPos.distanceTo(targetPos);

        if (dist > 5.0) {
            sendMsg(p, "§cToo far: " + String.format("%.1f", dist) + " blocks (max 5.0)");
            return false;
        }

        BlockPos below = targetBlock.below();
        if (!MC.level.getBlockState(below).isSolidRender(MC.level, below)) {
            sendMsg(p, "§cNo solid block below target");
            return false;
        }

        if (!MC.level.getBlockState(targetBlock).isAir()) {
            sendMsg(p, "§cTarget block is not air");
            return false;
        }

        return true;
    }

    private void executeSequence(LocalPlayer p, ClientLevel w, BlockPos railPos) {
        if (p == null || w == null || railPos == null) return;

        try {
            int crossbowSlot = findChargedCrossbow(p);
            if (crossbowSlot == -1) { sendMsg(p, "No charged crossbow"); return; }
            if (!hasRail(p)) { sendMsg(p, "No rails"); return; }
            if (!hasItem(p, Items.TNT_MINECART)) { sendMsg(p, "No TNT minecart"); return; }
            if (!hasItem(p, Items.FLINT_AND_STEEL)) { sendMsg(p, "No flint and steel"); return; }
            if (SAFE_MODE && !hasItem(p, Items.OAK_SLAB)) { sendMsg(p, "No oak slab"); return; }

            BlockPos firePos = calcFirePos(p, railPos);
            if (firePos == null) { sendMsg(p, "No space for fire"); return; }

            MC.execute(() -> {
                swapToItemHotbar(p, Items.RAIL);
                if (!hasItem(p, Items.RAIL)) swapToItemHotbar(p, Items.POWERED_RAIL);
                rotateAndSendPacket(p, railPos);
                clickOnBlockBelow(p, railPos);
            });

            MC.execute(() -> {
                swapToItemHotbar(p, Items.TNT_MINECART);
                rotateAndSendPacket(p, railPos);
                clickOnBlock(p, railPos);
            });

            MC.execute(() -> {
                swapToItemHotbar(p, Items.FLINT_AND_STEEL);
                rotateAndSendPacket(p, firePos);
                clickOnBlockBelow(p, firePos);
            });

            if (SAFE_MODE) {
                BlockPos safePos = calcSafePos(p, firePos);
                if (safePos != null) {
                    MC.execute(() -> {
                        swapToItemHotbar(p, Items.OAK_SLAB);
                        rotateAndSendPacket(p, safePos);
                        clickOnBlockBelow(p, safePos);
                    });
                }
            }

            MC.execute(() -> {
                p.getInventory().setSelectedSlot(crossbowSlot);
                if (MC.getConnection() != null) {
                    MC.getConnection().send(new ServerboundSetCarriedItemPacket(crossbowSlot));
                }
                rotateAndSendPacket(p, railPos);
                MC.options.keyUse.setDown(true);
            });

            sleep(100);

            MC.execute(() -> {
                if (MC.getConnection() != null) {
                    MC.getConnection().send(new ServerboundUseItemPacket(
                            InteractionHand.MAIN_HAND, 0, p.getYRot(), p.getXRot()
                    ));
                }
                MC.options.keyUse.setDown(false);
                p.swing(InteractionHand.MAIN_HAND);
            });

            lastAttack = System.currentTimeMillis();
            failCount = 0;
            if (DEBUG_MODE) sendMsg(p, "BOOM!");
        } catch (Exception e) {
            failCount++;
            lastAttack = System.currentTimeMillis();
            if (DEBUG_MODE) sendMsg(p, "Error: " + e.getMessage());
        }
    }

    private void clickOnBlock(LocalPlayer p, BlockPos pos) {
        MultiPlayerGameMode im = MC.gameMode;
        if (im == null) return;
        BlockHitResult hit = new BlockHitResult(
                Vec3.atCenterOf(pos).add(0, 0.5, 0), Direction.UP, pos, false
        );
        im.useItemOn(p, InteractionHand.MAIN_HAND, hit);
        p.swing(InteractionHand.MAIN_HAND);
    }

    private void clickOnBlockBelow(LocalPlayer p, BlockPos pos) {
        MultiPlayerGameMode im = MC.gameMode;
        if (im == null) return;
        BlockPos below = pos.below();
        BlockHitResult hit = new BlockHitResult(
                Vec3.atCenterOf(below).add(0, 0.5, 0), Direction.UP, below, false
        );
        im.useItemOn(p, InteractionHand.MAIN_HAND, hit);
        p.swing(InteractionHand.MAIN_HAND);
    }

    private boolean swapToItemHotbar(LocalPlayer p, Item item) {
        if (p == null || item == null) return false;
        for (int i = 0; i < 9; i++) {
            if (p.getInventory().getItem(i).getItem() == item) {
                p.getInventory().setSelectedSlot(i);
                if (MC.getConnection() != null) {
                    MC.getConnection().send(new ServerboundSetCarriedItemPacket(i));
                }
                return true;
            }
        }
        return false;
    }

    private void rotateAndSendPacket(LocalPlayer p, BlockPos pos) {
        if (p == null || pos == null) return;

        Vec3 target = Vec3.atCenterOf(pos);
        Vec3 eye = p.getEyePosition(1.0f);
        Vec3 dir = target.subtract(eye).normalize();

        double yaw = Math.toDegrees(Math.atan2(-dir.x, dir.z));
        double pitch = Mth.clamp(Math.toDegrees(-Math.asin(dir.y)), -90.0, 90.0);

        p.setYRot((float) yaw);
        p.setXRot((float) pitch);

        if (MC.getConnection() != null) {
            MC.getConnection().send(new ServerboundMovePlayerPacket.PosRot(
                    p.getX(), p.getY(), p.getZ(), (float) yaw, (float) pitch,
                    p.onGround(), p.horizontalCollision
            ));
        }
    }

    private BlockPos calcRailPos(LocalPlayer p, ClientLevel w, Player target) {
        Vec3 pPos = Vec3.atCenterOf(p.blockPosition());
        Vec3 tPos = Vec3.atCenterOf(target.blockPosition());
        Vec3 dir = tPos.subtract(pPos).normalize();

        BlockPos targetBlock = target.blockPosition();
        BlockPos railBlock;

        if (Math.abs(dir.x) > Math.abs(dir.z)) {
            railBlock = targetBlock.relative(dir.x > 0 ? Direction.WEST : Direction.EAST);
        } else {
            railBlock = targetBlock.relative(dir.z > 0 ? Direction.NORTH : Direction.SOUTH);
        }

        if (!w.getBlockState(railBlock.below()).isSolidRender(w, railBlock.below())) return null;
        if (!w.getBlockState(railBlock).isAir()) return null;

        return railBlock;
    }

    private BlockPos calcFirePos(LocalPlayer p, BlockPos railPos) {
        Vec3 pPos = Vec3.atCenterOf(p.blockPosition());
        Vec3 rPos = Vec3.atCenterOf(railPos);
        Vec3 dir = rPos.subtract(pPos).normalize();

        BlockPos fire;
        if (Math.abs(dir.x) > Math.abs(dir.z)) {
            fire = railPos.relative(dir.x > 0 ? Direction.WEST : Direction.EAST);
        } else {
            fire = railPos.relative(dir.z > 0 ? Direction.NORTH : Direction.SOUTH);
        }

        if (MC.level == null || !MC.level.getBlockState(fire).isAir()) return null;
        return fire;
    }

    private BlockPos calcSafePos(LocalPlayer p, BlockPos firePos) {
        Vec3 pPos = Vec3.atCenterOf(p.blockPosition());
        Vec3 fPos = Vec3.atCenterOf(firePos);
        Vec3 dir = pPos.subtract(fPos).normalize();

        BlockPos safe;
        if (Math.abs(dir.x) > Math.abs(dir.z)) {
            safe = firePos.relative(dir.x > 0 ? Direction.EAST : Direction.WEST);
        } else {
            safe = firePos.relative(dir.z > 0 ? Direction.SOUTH : Direction.NORTH);
        }

        safe = new BlockPos(safe.getX(), p.blockPosition().getY(), safe.getZ());

        if (MC.level == null || !MC.level.getBlockState(safe).isAir()) return null;
        return safe;
    }

    private BlockPos getBlockFromCrosshair(LocalPlayer p) {
        if (MC.hitResult instanceof BlockHitResult hit) {
            return hit.getBlockPos().above();
        }
        return null;
    }

    private Player findNearestPlayer(LocalPlayer p, ClientLevel w) {
        Player best = null;
        double bestDist = Double.MAX_VALUE;

        for (Player player : w.players()) {
            if (player != p && !player.isSpectator()) {
                if (FRIENDS.contains(player.getName().getString().toLowerCase())) continue;

                double d = p.distanceToSqr(player);
                if (d < RANGE * RANGE && d < bestDist) {
                    bestDist = d;
                    best = player;
                }
            }
        }
        return best;
    }

    private int findChargedCrossbow(LocalPlayer p) {
        for (int i = 0; i < 36; i++) {
            if (p.getInventory().getItem(i).getItem() == Items.CROSSBOW &&
                    CrossbowItem.isCharged(p.getInventory().getItem(i))) {
                return i;
            }
        }
        return -1;
    }

    private boolean hasItem(LocalPlayer p, Item item) {
        for (int i = 0; i < 36; i++) {
            if (p.getInventory().getItem(i).getItem() == item) return true;
        }
        return false;
    }

    private boolean hasRail(LocalPlayer p) {
        return hasItem(p, Items.RAIL) || hasItem(p, Items.POWERED_RAIL);
    }

    private void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    private void sendMsg(LocalPlayer p, String msg) {
        if (p != null) {
            MutableComponent text = Component.literal("[AXC] ");
            text.withStyle(s -> s.withColor(0xFFAA00));
            text.append(Component.literal(msg));
            p.sendSystemMessage(text);
        }
    }

    private static void resetAllSettings() {
        RANGE = 5.0;
        BASE_DELAY_MS = 150;
        SPEED_MULTIPLIER = 1.0f;
        MAX_FAILS = 5;
        DEBUG_MODE = false;
        ONE_CLICK_MODE = false;
        SAFE_MODE = false;
    }

    public static class AXCSettingsScreen extends Screen {
        public AXCSettingsScreen() {
            super(Component.literal("AutoXBowCart Settings"));
        }

        @Override
        protected void init() {
            int cx = this.width / 2;
            int y = 30;

            this.addRenderableWidget(new AbstractSliderButton(cx - 100, y, 200, 20,
                    Component.literal("Range: " + String.format("%.1f", RANGE)),
                    RANGE / 10.0) {
                @Override
                protected void updateMessage() {
                    RANGE = Math.round(this.value * 100) / 10.0;
                    this.setMessage(Component.literal("Range: " + String.format("%.1f", RANGE)));
                }
                @Override
                protected void applyValue() {}
            });
            y += 25;

            this.addRenderableWidget(new AbstractSliderButton(cx - 100, y, 200, 20,
                    Component.literal("Speed: " + String.format("%.1fx", SPEED_MULTIPLIER)),
                    (SPEED_MULTIPLIER - 1.0) / 19.0) {
                @Override
                protected void updateMessage() {
                    SPEED_MULTIPLIER = Math.round((1.0 + this.value * 19.0) * 10) / 10f;
                    this.setMessage(Component.literal("Speed: " + String.format("%.1fx", SPEED_MULTIPLIER)));
                }
                @Override
                protected void applyValue() {}
            });
            y += 25;

            this.addRenderableWidget(new AbstractSliderButton(cx - 100, y, 200, 20,
                    Component.literal("Max Fails: " + MAX_FAILS),
                    MAX_FAILS / 20.0) {
                @Override
                protected void updateMessage() {
                    MAX_FAILS = Math.max(1, (int) (this.value * 20));
                    this.setMessage(Component.literal("Max Fails: " + MAX_FAILS));
                }
                @Override
                protected void applyValue() {}
            });
            y += 35;

            this.addRenderableWidget(Button.builder(
                    Component.literal("One-Click Mode: " + (ONE_CLICK_MODE ? "§aON" : "§cOFF")),
                    btn -> {
                        ONE_CLICK_MODE = !ONE_CLICK_MODE;
                        btn.setMessage(Component.literal("One-Click Mode: " + (ONE_CLICK_MODE ? "§aON" : "§cOFF")));
                    }
            ).bounds(cx - 100, y, 200, 20).build());
            y += 25;

            this.addRenderableWidget(Button.builder(
                    Component.literal("Safe Mode: " + (SAFE_MODE ? "§aON" : "§cOFF")),
                    btn -> {
                        SAFE_MODE = !SAFE_MODE;
                        btn.setMessage(Component.literal("Safe Mode: " + (SAFE_MODE ? "§aON" : "§cOFF")));
                    }
            ).bounds(cx - 100, y, 200, 20).build());
            y += 35;

            this.addRenderableWidget(Button.builder(
                    Component.literal("Toggle Key: " + toggleKey.getKey().getDisplayName().getString()),
                    btn -> {
                        waitingForKey = "toggle";
                        if (MC.player != null) MC.player.sendSystemMessage(Component.literal("§ePress new key..."));
                    }
            ).bounds(cx - 100, y, 200, 20).build());
            y += 25;

            this.addRenderableWidget(Button.builder(
                    Component.literal("One-Click Key: " + oneClickKey.getKey().getDisplayName().getString()),
                    btn -> {
                        waitingForKey = "oneclick";
                        if (MC.player != null) MC.player.sendSystemMessage(Component.literal("§ePress new key..."));
                    }
            ).bounds(cx - 100, y, 200, 20).build());
            y += 35;

            this.addRenderableWidget(Button.builder(
                    Component.literal("Debug Mode: " + (DEBUG_MODE ? "§aON" : "§cOFF")),
                    btn -> {
                        DEBUG_MODE = !DEBUG_MODE;
                        btn.setMessage(Component.literal("Debug Mode: " + (DEBUG_MODE ? "§aON" : "§cOFF")));
                    }
            ).bounds(cx - 100, y, 200, 20).build());
            y += 35;

            this.addRenderableWidget(Button.builder(
                    Component.literal("§cReset Settings"),
                    btn -> {
                        resetAllSettings();
                        MC.setScreen(new AXCSettingsScreen());
                    }
            ).bounds(cx - 100, y, 95, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("§aDone"),
                    btn -> this.onClose()
            ).bounds(cx + 5, y, 95, 20).build());
        }
    }
}
