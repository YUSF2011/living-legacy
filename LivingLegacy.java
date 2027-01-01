package legacy;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

public class LivingLegacy implements ModInitializer {
    static class Data { Map<String, Record> players = new HashMap<>(); double daysAway = 7; }
    static class Record {
        String name, dim, item, helper, ghost;
        double x, y, z;
        long lastSeen;
        int amount;
        boolean spawned, cleanup;
    }

    private static final String[][] QUESTS = {
        {"minecraft:bread", "8"}, {"minecraft:torch", "32"}, {"minecraft:iron_ingot", "6"},
        {"minecraft:oak_log", "32"}, {"minecraft:cooked_beef", "10"}, {"minecraft:lantern", "4"}
    };
    private final Gson gson = new Gson();
    private Data data = new Data();
    private int ticks;

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(this::load);
        ServerLifecycleEvents.SERVER_STOPPING.register(this::save);

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerPlayer p = handler.player;
            Record r = data.players.computeIfAbsent(p.getStringUUID(), k -> new Record());
            r.name = p.getScoreboardName();
            r.dim = p.level().dimension().identifier().toString();
            r.x = p.getX(); r.y = p.getY(); r.z = p.getZ();
            r.lastSeen = System.currentTimeMillis();
            save(server);
        });

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerPlayer p = handler.player;
            Record r = data.players.get(p.getStringUUID());
            if (r == null) return;
            r.lastSeen = System.currentTimeMillis();
            if (r.spawned) r.cleanup = true;
            r.spawned = false;
            r.item = null;
            r.ghost = null;
            if (r.helper != null) {
                p.sendSystemMessage(Component.literal(r.helper + " looked after your legacy while you were away."));
                run(server, "give " + r.name + " minecraft:golden_apple 2");
                r.helper = null;
            }
            save(server);
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (++ticks % 200 != 0) return;
            for (Map.Entry<String, Record> e : data.players.entrySet()) {
                Record r = e.getValue();
                boolean online = server.getPlayerList().getPlayer(UUID.fromString(e.getKey())) != null;
                if (r.cleanup) {
                    // Runs while the owner is online, so the chunk at their logout spot is loaded
                    if (online) { run(server, "kill @e[tag=" + tag(e.getKey()) + "]"); r.cleanup = false; }
                    continue;
                }
                long away = System.currentTimeMillis() - r.lastSeen;
                if (online || r.spawned || r.helper != null || away < (long) (data.daysAway * 86_400_000L)) continue;
                for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                    if (p.level().dimension().identifier().toString().equals(r.dim)
                            && p.distanceToSqr(r.x, r.y, r.z) < 48 * 48) {
                        spawn(server, e.getKey(), r);
                        break;
                    }
                }
            }
        });

        UseEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (world.isClientSide() || !(player instanceof ServerPlayer p)) return InteractionResult.PASS;
            for (Record r : data.players.values()) {
                if (!entity.getUUID().toString().equals(r.ghost)) continue;
                if (hand != InteractionHand.MAIN_HAND) return InteractionResult.SUCCESS;
                ItemStack held = p.getMainHandItem();
                String id = BuiltInRegistries.ITEM.getKey(held.getItem()).toString();
                if (!id.equals(r.item) || held.getCount() < r.amount) {
                    p.sendSystemMessage(Component.literal("Ghost of " + r.name + ": bring me "
                            + r.amount + " " + r.item.replace("minecraft:", "").replace('_', ' ') + "."));
                    return InteractionResult.SUCCESS;
                }
                held.shrink(r.amount);
                entity.discard();
                r.ghost = null;
                r.helper = p.getScoreboardName();
                run(p.level().getServer(), "give " + r.helper + " minecraft:diamond 3");
                run(p.level().getServer(), "xp add " + r.helper + " 100 points");
                p.sendSystemMessage(Component.literal("You honoured " + r.name + "'s legacy."));
                save(p.level().getServer());
                return InteractionResult.SUCCESS;
            }
            return InteractionResult.PASS;
        });
    }

    private void spawn(MinecraftServer server, String owner, Record r) {
        String[] q = QUESTS[ThreadLocalRandom.current().nextInt(QUESTS.length)];
        r.item = q[0];
        r.amount = Integer.parseInt(q[1]);
        UUID id = UUID.randomUUID();
        r.ghost = id.toString();
        long hi = id.getMostSignificantBits(), lo = id.getLeastSignificantBits();
        String uuid = "[I;" + (int) (hi >> 32) + "," + (int) hi + "," + (int) (lo >> 32) + "," + (int) lo + "]";
        run(server, "execute in " + r.dim + " run summon minecraft:armor_stand " + r.x + " " + r.y + " " + r.z
                + " {UUID:" + uuid + ",Tags:[\"" + tag(owner) + "\"],Invulnerable:1b,Glowing:1b,ShowArms:1b,"
                + "DisabledSlots:4144959,CustomNameVisible:1b,CustomName:\"Ghost of " + r.name + "\","
                + "equipment:{head:{id:\"minecraft:player_head\",count:1,components:{\"minecraft:profile\":{name:\""
                + r.name + "\"}}}}}");
        r.spawned = true;
        save(server);
    }

    private static String tag(String owner) { return "lg_" + owner.replace("-", ""); }

    private static void run(MinecraftServer server, String command) {
        server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withSuppressedOutput(), command);
    }

    private Path file(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve("living_legacy.json");
    }

    private void load(MinecraftServer server) {
        data = new Data();
        try {
            if (Files.exists(file(server)))
                data = gson.fromJson(Files.readString(file(server)), new TypeToken<Data>() {}.getType());
        } catch (Exception e) {
            throw new IllegalStateException("Could not read living_legacy.json", e);
        }
    }

    private void save(MinecraftServer server) {
        try { Files.writeString(file(server), gson.toJson(data)); }
        catch (Exception e) { System.err.println("Living Legacy save failed: " + e); }
    }
}
