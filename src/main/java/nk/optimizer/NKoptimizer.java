package nk.optimizer;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.title.Title;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.command.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.*;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.util.*;

public class NKoptimizer extends JavaPlugin implements Listener {
    private static class Activity { final Set<String> parts = new HashSet<>(); int pulses; }
    private static final String PREFIX = "<bold><gradient:#ff4fa3:#ffc04d>NKoptimizer</gradient></bold> <dark_gray>»</dark_gray> ";

    private final Map<String, UUID> placed = new HashMap<>();
    private final Map<String, Activity> activity = new HashMap<>();
    private final Map<String, Integer> streak = new HashMap<>();
    private final Set<String> frozenChunks = new HashSet<>();
    private final Set<UUID> frozenPlayers = new HashSet<>();
    private String lastStats = "No redstone activity.";
    private NamespacedKey deathKey;
    private File dataFile;
    private int countdown;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        deathKey = new NamespacedKey(this, "death_drop");
        dataFile = new File(getDataFolder(), "placed.yml");
        YamlConfiguration y = YamlConfiguration.loadConfiguration(dataFile);
        for (String k : y.getKeys(false)) placed.put(k, UUID.fromString(y.getString(k)));
        getServer().getPluginManager().registerEvents(this, this);
        countdown = interval();
        getServer().getScheduler().runTaskTimer(this, this::tickClear, 20, 20);
        getServer().getScheduler().runTaskTimer(this, this::checkLag, 100, 100);
        getServer().getScheduler().runTaskTimer(this, this::save, 6000, 6000);
        getLogger().info("NKoptimizer v2 enabled");
    }

    @Override
    public void onDisable() { save(); }

    private void save() {
        YamlConfiguration y = new YamlConfiguration();
        placed.forEach((k, v) -> y.set(k, v.toString()));
        try { y.save(dataFile); } catch (IOException e) { getLogger().warning(e.getMessage()); }
    }

    private int interval() { return Math.max(15, getConfig().getInt("clear-interval-seconds", 120)); }
    private static String key(Block b) { return b.getWorld().getName() + ";" + b.getX() + ";" + b.getY() + ";" + b.getZ(); }
    private static String chunk(Block b) { return b.getWorld().getName() + ";" + (b.getX() >> 4) + ";" + (b.getZ() >> 4); }
    private static Component mm(String s) { return MiniMessage.miniMessage().deserialize(s); }
    private void say(String s) { getServer().broadcast(mm(PREFIX + s)); }

    // ---- Clear drops ----
    private void tickClear() {
        countdown--;
        if (countdown > 0 && countdown <= 10) {
            String color = countdown <= 3 ? "red" : "yellow";
            say("<bold><" + color + ">Clearing drops in <white>" + countdown + "</white>...");
            for (Player p : getServer().getOnlinePlayers())
                p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 0.6f, 1f);
        }
        if (countdown <= 0) { clearDrops(); countdown = interval(); }
    }

    private void clearDrops() {
        int count = 0;
        for (World w : getServer().getWorlds()) {
            for (Item item : w.getEntitiesByClass(Item.class)) {
                if (item.getPersistentDataContainer().has(deathKey)) continue;
                item.remove();
                count++;
            }
        }
        say("<bold><green>Cleared <white>" + count + "</white> dropped items!");
    }

    @EventHandler(ignoreCancelled = true)
    public void onDeath(PlayerDeathEvent e) {
        Location l = e.getEntity().getLocation();
        getServer().getScheduler().runTaskLater(this, () -> {
            for (Entity en : l.getWorld().getNearbyEntities(l, 4, 4, 4))
                if (en instanceof Item && en.getTicksLived() <= 3)
                    en.getPersistentDataContainer().set(deathKey, PersistentDataType.BYTE, (byte) 1);
        }, 1);
    }

    // ---- Redstone ----
    private static boolean diode(Material m) { return m == Material.REPEATER || m == Material.COMPARATOR; }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        Block b = e.getBlock();
        Player p = e.getPlayer();
        if (frozen(p)) { e.setCancelled(true); return; }
        if (!diode(b.getType())) return;
        if (!p.hasPermission("nkoptimizer.bypass")) {
            long mine = placed.entrySet().stream().filter(en -> {
                if (!en.getValue().equals(p.getUniqueId())) return false;
                String[] s = en.getKey().split(";");
                int x = Integer.parseInt(s[1]), y = Integer.parseInt(s[2]), z = Integer.parseInt(s[3]);
                return s[0].equals(b.getWorld().getName()) && x >> 4 == b.getX() >> 4 && z >> 4 == b.getZ() >> 4
                        && diode(b.getWorld().getBlockAt(x, y, z).getType());
            }).count();
            if (mine >= getConfig().getInt("lag.max-per-chunk", 80)) {
                e.setCancelled(true);
                p.sendMessage(mm(PREFIX + "<bold><red>Repeater/comparator limit reached in this chunk!"));
                return;
            }
        }
        placed.put(key(b), p.getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) { placed.remove(key(e.getBlock())); }

    @EventHandler
    public void onRedstone(BlockRedstoneEvent e) {
        Block b = e.getBlock();
        String c = chunk(b);
        if (frozenChunks.contains(c)) { e.setNewCurrent(e.getOldCurrent()); return; }
        if (!diode(b.getType())) return;
        Activity a = activity.computeIfAbsent(c, k -> new Activity());
        a.parts.add(key(b));
        a.pulses++;
    }

    @EventHandler(ignoreCancelled = true)
    public void onPhysics(BlockPhysicsEvent e) {
        Material m = e.getBlock().getType();
        if ((diode(m) || m == Material.REDSTONE_WIRE || m == Material.OBSERVER)
                && frozenChunks.contains(chunk(e.getBlock()))) e.setCancelled(true);
    }

    private void checkLag() {
        Set<String> hot = new HashSet<>();
        StringBuilder stats = new StringBuilder();
        activity.forEach((c, a) -> {
            stats.append(c.replace(';', ' ')).append(": parts=").append(a.parts.size())
                    .append(" pulses=").append(a.pulses).append('\n');
            if (a.parts.size() >= getConfig().getInt("lag.min-parts", 30)
                    && a.pulses >= getConfig().getInt("lag.min-pulses", 100)) hot.add(c);
        });
        if (!activity.isEmpty()) lastStats = stats.toString();
        streak.keySet().retainAll(hot);
        for (String c : hot) {
            if (streak.merge(c, 1, Integer::sum) >= 2) {
                punish(c, activity.get(c));
                streak.remove(c);
            }
        }
        activity.clear();
    }

    private void punish(String c, Activity a) {
        frozenChunks.add(c);
        Map<UUID, Integer> owners = new HashMap<>();
        for (String k : a.parts) {
            UUID id = placed.get(k);
            if (id != null) owners.merge(id, 1, Integer::sum);
        }
        var top = owners.entrySet().stream().max(Map.Entry.comparingByValue()).orElse(null);
        say("<bold><aqua>Lag machine frozen!</aqua></bold> <gray>(chunk " + c.replace(';', ' ') + ")");
        // Only the builder is punished, never bystanders
        if (top == null || top.getValue() < a.parts.size() * 0.7) return;
        OfflinePlayer p = Bukkit.getOfflinePlayer(top.getKey());
        Player online = p.getPlayer();
        if (online != null && online.hasPermission("nkoptimizer.bypass")) return;
        frozenPlayers.add(p.getUniqueId());
        say("<bold><dark_red>⚠ Bobo detected trying to lag the server: <yellow>" + p.getName());
        if (online != null) online.showTitle(Title.title(mm("<bold><aqua>YOU ARE FROZEN"), mm("<red>Lag machine detected")));
        getServer().getScheduler().runTaskLater(this, () -> {
            if (!frozenPlayers.remove(p.getUniqueId())) return;
            p.ban("Bobo detected trying to lag the server", Duration.ofHours(1), "NKoptimizer");
            Player now = p.getPlayer();
            if (now != null) now.kick(mm("<bold><red>Bobo detected trying to lag the server</red></bold>\n<gray>Banned for 1 hour"));
        }, 100);
    }

    // ---- Freeze ----
    private boolean frozen(Player p) { return frozenPlayers.contains(p.getUniqueId()); }

    @EventHandler public void onMove(PlayerMoveEvent e) { if (frozen(e.getPlayer()) && e.hasChangedPosition()) e.setCancelled(true); }
    @EventHandler public void onInteract(PlayerInteractEvent e) { if (frozen(e.getPlayer())) e.setCancelled(true); }
    @EventHandler public void onFrozenBreak(BlockBreakEvent e) { if (frozen(e.getPlayer())) e.setCancelled(true); }

    // ---- Commands ----
    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] args) {
        String sub = args.length == 0 ? "" : args[0].toLowerCase();
        switch (sub) {
            case "clear" -> clearDrops();
            case "unfreeze" -> {
                frozenChunks.clear(); frozenPlayers.clear(); streak.clear();
                s.sendMessage(mm(PREFIX + "<bold><green>Everything unfrozen."));
            }
            case "check" -> s.sendMessage(mm(PREFIX + "<yellow>v2 | last redstone activity:\n<white>" + lastStats));
            default -> s.sendMessage(mm(PREFIX + "<yellow>/nkopt clear | check | unfreeze"));
        }
        return true;
    }
}
