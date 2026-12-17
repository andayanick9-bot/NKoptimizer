package nk.optimizer;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.command.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.*;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.util.*;

public class NKoptimizer extends JavaPlugin implements Listener {
    private static class Activity { final Set<String> repeaters = new HashSet<>(); int pulses; }
    private record Death(Location at, long time) {}

    private final Map<String, UUID> placed = new HashMap<>();
    private final Map<String, Activity> activity = new HashMap<>();
    private final Map<String, Integer> streak = new HashMap<>();
    private final Set<String> frozenChunks = new HashSet<>();
    private final Set<UUID> frozenPlayers = new HashSet<>();
    private final List<Death> deaths = new ArrayList<>();
    private File dataFile;
    private int countdown;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        dataFile = new File(getDataFolder(), "placed.yml");
        YamlConfiguration y = YamlConfiguration.loadConfiguration(dataFile);
        for (String k : y.getKeys(false)) placed.put(k, UUID.fromString(y.getString(k)));
        getServer().getPluginManager().registerEvents(this, this);
        countdown = interval();
        getServer().getScheduler().runTaskTimer(this, this::tickClear, 20, 20);
        long window = getConfig().getInt("detect.window-seconds") * 20L;
        getServer().getScheduler().runTaskTimer(this, this::checkLag, window, window);
        getServer().getScheduler().runTaskTimer(this, this::save, 6000, 6000);
    }

    @Override
    public void onDisable() { save(); }

    private void save() {
        YamlConfiguration y = new YamlConfiguration();
        placed.forEach((k, v) -> y.set(k, v.toString()));
        try { y.save(dataFile); } catch (IOException e) { getLogger().warning("Di ma-save: " + e.getMessage()); }
    }

    private int interval() { return Math.max(15, getConfig().getInt("clear-interval-seconds")); }

    private static String key(Block b) { return b.getWorld().getName() + ";" + b.getX() + ";" + b.getY() + ";" + b.getZ(); }
    private static String chunk(Block b) { return b.getWorld().getName() + ";" + (b.getX() >> 4) + ";" + (b.getZ() >> 4); }

    private void say(String msg, NamedTextColor color) {
        getServer().broadcast(Component.text("[NKoptimizer] " + msg, color));
    }

    // ---- Clear drops ----
    private void tickClear() {
        countdown--;
        if (countdown > 0 && countdown <= 10) say("Clear drops in " + countdown + "...", NamedTextColor.YELLOW);
        if (countdown <= 0) { clearDrops(); countdown = interval(); }
    }

    private void clearDrops() {
        long now = System.currentTimeMillis();
        deaths.removeIf(d -> now - d.time() > 300_000);
        int count = 0;
        for (World w : getServer().getWorlds()) {
            for (Item item : w.getEntitiesByClass(Item.class)) {
                // ligtas: bagong tapon, may custom name, at gamit ng namatay
                if (item.getTicksLived() < 600 || item.getItemStack().getItemMeta().hasDisplayName()) continue;
                Location l = item.getLocation();
                if (deaths.stream().anyMatch(d -> d.at().getWorld().equals(w) && d.at().distanceSquared(l) < 100)) continue;
                item.remove();
                count++;
            }
        }
        say("Na-clear ang " + count + " drops.", NamedTextColor.GREEN);
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        deaths.add(new Death(e.getEntity().getLocation(), System.currentTimeMillis()));
    }

    // ---- Redstone tracking ----
    private static boolean tracked(Material m) {
        return m == Material.REPEATER || m == Material.COMPARATOR || m == Material.OBSERVER;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        if (tracked(e.getBlock().getType())) placed.put(key(e.getBlock()), e.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) { placed.remove(key(e.getBlock())); }

    @EventHandler
    public void onRedstone(BlockRedstoneEvent e) {
        Block b = e.getBlock();
        String c = chunk(b);
        if (frozenChunks.contains(c)) { e.setNewCurrent(e.getOldCurrent()); return; }
        if (b.getType() != Material.REPEATER) return;
        Activity a = activity.computeIfAbsent(c, k -> new Activity());
        a.repeaters.add(key(b));
        a.pulses++;
    }

    @EventHandler(ignoreCancelled = true)
    public void onPhysics(BlockPhysicsEvent e) {
        Material m = e.getBlock().getType();
        if ((tracked(m) || m == Material.REDSTONE_WIRE) && frozenChunks.contains(chunk(e.getBlock()))) e.setCancelled(true);
    }

    private void checkLag() {
        boolean lagging = getServer().getAverageTickTime() >= getConfig().getDouble("detect.min-mspt");
        Set<String> hot = new HashSet<>();
        activity.forEach((c, a) -> {
            if (lagging && a.repeaters.size() >= getConfig().getInt("detect.min-active-repeaters")
                    && a.pulses >= getConfig().getInt("detect.min-pulses")) hot.add(c);
        });
        streak.keySet().retainAll(hot);
        for (String c : hot) {
            if (streak.merge(c, 1, Integer::sum) >= getConfig().getInt("detect.windows-in-a-row")) {
                punish(c, activity.get(c));
                streak.remove(c);
            }
        }
        activity.clear();
    }

    private void punish(String c, Activity a) {
        frozenChunks.add(c);
        Map<UUID, Integer> owners = new HashMap<>();
        for (String k : a.repeaters) {
            UUID id = placed.get(k);
            if (id != null) owners.merge(id, 1, Integer::sum);
        }
        var top = owners.entrySet().stream().max(Map.Entry.comparingByValue()).orElse(null);
        String where = c.replace(';', ' ') + " (chunk)";
        getLogger().warning("Lag machine na-freeze sa " + where);
        // Ang naglagay lang ang paparusahan, hindi ang mga nakatayo sa malapit
        if (top == null || top.getValue() < getConfig().getInt("detect.culprit-min-placed")
                || top.getValue() < a.repeaters.size() * getConfig().getDouble("detect.culprit-min-share")) {
            Bukkit.broadcast(Component.text("[NKoptimizer] Na-freeze ang redstone sa " + where + ", paki-check."), "nkoptimizer.admin");
            return;
        }
        OfflinePlayer p = Bukkit.getOfflinePlayer(top.getKey());
        Player online = p.getPlayer();
        if (online != null && online.hasPermission("nkoptimizer.bypass")) return;
        frozenPlayers.add(p.getUniqueId());
        say("Bobo detected trying to lag the server: " + p.getName(), NamedTextColor.RED);
        if (!getConfig().getBoolean("auto-ban")) return;
        getServer().getScheduler().runTaskLater(this, () -> {
            if (!frozenPlayers.remove(p.getUniqueId())) return; // in-unfreeze ng admin
            String reason = "Bobo detected trying to lag the server";
            p.ban(reason, Duration.ofHours(getConfig().getInt("ban-hours")), "NKoptimizer");
            Player now = p.getPlayer();
            if (now != null) now.kick(Component.text(reason, NamedTextColor.RED));
        }, 100);
    }

    // ---- Player freeze ----
    private boolean frozen(Player p) { return frozenPlayers.contains(p.getUniqueId()); }

    @EventHandler public void onMove(PlayerMoveEvent e) { if (frozen(e.getPlayer()) && e.hasChangedPosition()) e.setCancelled(true); }
    @EventHandler public void onInteract(PlayerInteractEvent e) { if (frozen(e.getPlayer())) e.setCancelled(true); }
    @EventHandler public void onFrozenPlace(BlockPlaceEvent e) { if (frozen(e.getPlayer())) e.setCancelled(true); }
    @EventHandler public void onFrozenBreak(BlockBreakEvent e) { if (frozen(e.getPlayer())) e.setCancelled(true); }

    // ---- Commands ----
    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] args) {
        if (args.length == 0) return false;
        switch (args[0].toLowerCase()) {
            case "clear" -> clearDrops();
            case "unfreeze" -> {
                frozenChunks.clear(); frozenPlayers.clear(); streak.clear();
                s.sendMessage("Na-unfreeze na lahat.");
            }
            case "lag" -> {
                s.sendMessage("MSPT: " + String.format("%.1f", getServer().getAverageTickTime()));
                getServer().getWorlds().stream().flatMap(w -> Arrays.stream(w.getLoadedChunks()))
                        .sorted(Comparator.comparingInt((Chunk ch) -> ch.getEntities().length).reversed())
                        .limit(5).forEach(ch -> s.sendMessage(ch.getWorld().getName() + " x=" + (ch.getX() << 4)
                                + " z=" + (ch.getZ() << 4) + " entities=" + ch.getEntities().length));
            }
            default -> { return false; }
        }
        return true;
    }
              }
