package dev.seiken.practicepvp;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

public final class PracticePvP extends JavaPlugin implements Listener, TabExecutor {

    private enum Kind { DUEL, FFA }
    private enum State { SPAWNING, IDLE, INVITING, WAIT_ATTACK, FIGHTING, ENDING }

    private record Tier(String id, String botName, String skin, Material icon, String display,
                        List<String> lore, String preset, Map<String, Object> values) {}

    private record Area(String world, int x1, int y1, int z1, int x2, int y2, int z2) {
        boolean contains(Location l) {
            if (l.getWorld() == null || !l.getWorld().getName().equals(world)) return false;
            int x = l.getBlockX(), y = l.getBlockY(), z = l.getBlockZ();
            return x >= Math.min(x1, x2) && x <= Math.max(x1, x2)
                    && y >= Math.min(y1, y2) && y <= Math.max(y1, y2)
                    && z >= Math.min(z1, z2) && z <= Math.max(z1, z2);
        }
    }

    private static final class Bot {
        final String name;
        final Tier tier;
        final int number;
        final UUID owner;
        final Kind kind;
        String team;
        String kit;
        State state = State.SPAWNING;
        boolean ignoreTp;
        int tries;
        int tpAttempt;
        Location spawnLoc;
        boolean swapped;
        boolean aggressive;
        boolean webs;
        long tpGuardUntil;
        long expireAt, deadline, attackAt, removeAt;

        Bot(String name, Tier tier, int number, UUID owner, Kind kind) {
            this.name = name;
            this.tier = tier;
            this.number = number;
            this.owner = owner;
            this.kind = kind;
        }
    }

    private static final class Menu implements InventoryHolder {
        final String type;
        final Map<Integer, String> actions = new HashMap<>();
        Inventory inv;

        Menu(String type) { this.type = type; }

        @Override
        public Inventory getInventory() { return inv; }
    }

    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();
    // teks cadangan kalau key belum ada di config.yml lama
    private static final Map<String, String> DEFAULTS = Map.of(
            "btn-duel", "&bDuel with Bot",
            "duel-in-ffa", "&cDuel nggak bisa dimulai dari area FFA.");

    private final Map<String, Tier> tiers = new LinkedHashMap<>();
    private final Map<String, Bot> bots = new HashMap<>();
    private final Map<UUID, String[]> selection = new HashMap<>();
    private final Map<UUID, Long> cooldowns = new HashMap<>();
    private final Map<UUID, Location> pos1 = new HashMap<>();
    private final Map<UUID, Location> pos2 = new HashMap<>();
    private Location origSpawn;
    private int swapCount;

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void onEnable() {
        saveDefaultConfig();
        getLogger().info("Build 9: bot di-spawn langsung di titik pilihan lewat API PvpBot, tier mandiri, accept via sudo");
        loadTiers();
        Bukkit.getPluginManager().registerEvents(this, this);
        getCommand("practice").setExecutor(this);
        getCommand("pbot").setExecutor(this);
        Bukkit.getScheduler().runTaskTimer(this, this::tick, 10L, 10L);
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (!hookPvpBot()) getLogger().severe("Gagal terhubung ke PvpBot, tier nggak akan terpasang.");
        }, 20L);
    }

    @Override
    public void onDisable() {
        for (Bot b : new ArrayList<>(bots.values())) removeBot(b);
        while (swapCount > 0) restoreWorldSpawn();
    }

    private void loadTiers() {
        tiers.clear();
        YamlConfiguration data = new YamlConfiguration();
        try (InputStreamReader r = new InputStreamReader(getResource("tiers-data.yml"), StandardCharsets.UTF_8)) {
            data = YamlConfiguration.loadConfiguration(r);
        } catch (Exception e) {
            getLogger().severe("tiers-data.yml gagal dibaca: " + e.getMessage());
        }
        ConfigurationSection s = getConfig().getConfigurationSection("tiers");
        if (s == null) return;
        for (String id : s.getKeys(false)) {
            ConfigurationSection t = s.getConfigurationSection(id);
            if (t == null) continue;
            String tid = id.toUpperCase();
            Material icon = Material.matchMaterial(t.getString("icon", "IRON_SWORD"));
            if (icon == null) icon = Material.IRON_SWORD;
            ConfigurationSection d = data.getConfigurationSection(tid);
            String preset = t.getString("preset", d == null ? "medium" : d.getString("preset", "medium"));
            Map<String, Object> values = new LinkedHashMap<>();
            ConfigurationSection ds = d == null ? null : d.getConfigurationSection("settings");
            if (ds != null) for (String k : ds.getKeys(false)) values.put(k, ds.get(k));
            ConfigurationSection os = t.getConfigurationSection("override"); // penimpa opsional
            if (os != null) for (String k : os.getKeys(false)) values.put(k, os.get(k));
            String name = t.getString("name", "Bot" + id);
            if (name.length() > 14) name = name.substring(0, 14);
            tiers.put(tid, new Tier(tid, name, t.getString("skin", ""), icon,
                    t.getString("display", "&f" + id), t.getStringList("lore"), preset, values));
        }
    }

    // ---------------------------------------------------------------- tier (langsung ke PvpBot, sama kayak PvpBotDifficulty)

    private Object pvpPlugin;

    private boolean hookPvpBot() {
        try {
            pvpPlugin = Class.forName("com.stashes.pvpbot.PvpBotPlugin").getMethod("get").invoke(null);
            return pvpPlugin != null;
        } catch (Throwable t) {
            getLogger().severe("Hook PvpBot gagal: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            return false;
        }
    }

    /** Sama kayak PvpBotDifficulty: minta bot manager PvpBot spawn bot langsung di Location tertentu. */
    private boolean spawnAt(String name, Location loc) {
        try {
            if (pvpPlugin == null && !hookPvpBot()) return false;
            Object mgr = pvpPlugin.getClass().getMethod("bots").invoke(pvpPlugin);
            try {
                mgr.getClass().getMethod("spawn", String.class, Location.class).invoke(mgr, name, loc);
                return true;
            } catch (NoSuchMethodException ignored) {
                // versi lain: spawn(String, Location, skin)
            }
            for (Method m : mgr.getClass().getMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                if (m.getName().equals("spawn") && pt.length == 3 && pt[0] == String.class && pt[1] == Location.class) {
                    m.invoke(mgr, name, loc, null);
                    return true;
                }
            }
            getLogger().warning("PvpBot nggak punya method spawn(String, Location), pakai cara console.");
            return false;
        } catch (Throwable t) {
            getLogger().warning("Spawn lewat API PvpBot gagal: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            return false;
        }
    }

    private void clearOwner(String name) {
        try {
            if (pvpPlugin == null) return;
            Object mgr = pvpPlugin.getClass().getMethod("bots").invoke(pvpPlugin);
            Object own = mgr.getClass().getMethod("ownership").invoke(mgr);
            own.getClass().getMethod("clearOwner", String.class).invoke(own, name);
        } catch (Throwable ignored) {
            // opsional
        }
    }

    private boolean applyDifficulty(Bot b, boolean aggressive, boolean webs) {
        try {
            if (pvpPlugin == null && !hookPvpBot()) return false;
            Map<String, Object> map = new LinkedHashMap<>();
            Object preset = Class.forName("com.stashes.pvpbot.bot.BotDifficulty")
                    .getMethod("preset", String.class).invoke(null, b.tier.preset());
            if (preset instanceof Map<?, ?> pm) {
                for (Map.Entry<?, ?> e : pm.entrySet()) map.put(String.valueOf(e.getKey()), e.getValue());
            }
            map.putAll(b.tier.values());
            if (b.tier.id().equals("LT3")) {
                map.put("cobwebs", webs);
                map.put("cobweb-cooldown", 600);
                map.put("cobweb-global-cooldown", 120);
            }
            YamlConfiguration yc = new YamlConfiguration();
            for (Map.Entry<String, Object> e : map.entrySet()) yc.set(e.getKey(), e.getValue());
            yc.set("auto-target", aggressive);
            yc.set("target-players", aggressive);
            yc.set("revenge", aggressive);
            yc.set("attack-invincible", false);
            yc.set("target-passive-mobs", false);
            pvpPlugin.getClass().getMethod("setBotSettings", String.class, ConfigurationSection.class)
                    .invoke(pvpPlugin, b.name, yc);
            dbg("tier " + b.tier.id() + " dipasang ke " + b.name + " (preset " + b.tier.preset() + ", "
                    + map.size() + " setelan, aggressive=" + aggressive + ")");
            return true;
        } catch (Throwable t) {
            getLogger().warning("Gagal pasang tier " + b.tier.id() + " ke " + b.name + ": "
                    + t.getClass().getSimpleName() + ": " + t.getMessage());
            return false;
        }
    }

    // ---------------------------------------------------------------- helpers

    private void dbg(String s) {
        if (getConfig().getBoolean("debug", false)) getLogger().info("[debug] " + s);
    }

    private Component c(String s) {
        return LEGACY.deserialize(s).decoration(TextDecoration.ITALIC, false);
    }

    private String m(String key, String... kv) {
        String s = getConfig().getString("messages." + key, DEFAULTS.getOrDefault(key, key));
        for (int i = 0; i + 1 < kv.length; i += 2) s = s.replace("{" + kv[i] + "}", kv[i + 1]);
        return s;
    }

    private void say(CommandSender to, String key, String... kv) {
        to.sendMessage(c(m("prefix") + m(key, kv)));
    }

    private void run(String cmd) {
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd);
    }

    private String faction(Tier t) { return "pb_" + t.id().toLowerCase(); }

    private String fmt(String tpl, Bot b, Player owner) {
        return tpl.replace("{bot}", b.name)
                .replace("{player}", owner == null ? "" : owner.getName())
                .replace("{skin}", b.tier.skin())
                .replace("{kit}", b.kit == null ? "" : b.kit)
                .replace("{faction}", faction(b.tier))
                .replace("{tier}", b.tier.id());
    }

    private void console(String path, Bot b, Player owner) {
        String cmd = getConfig().getString("commands." + path, "");
        if (cmd.isBlank()) return;
        String full = fmt(cmd, b, owner);
        dbg("console: " + full);
        run(full);
    }

    private String key(String name) { return name.toLowerCase(); }

    private String plainName(Bot b) {
        return "[Bot] " + b.name + " [" + b.tier.id() + "|" + b.number + "]";
    }

    private boolean hasBots(Player p) {
        for (Bot b : bots.values()) if (b.owner.equals(p.getUniqueId())) return true;
        return false;
    }

    private Bot find(Player p) {
        for (Bot b : bots.values()) {
            if (b.owner.equals(p.getUniqueId()) || b.name.equalsIgnoreCase(p.getName())) return b;
        }
        return null;
    }

    private Area area(String name) {
        ConfigurationSection a = getConfig().getConfigurationSection("areas." + name);
        if (a == null || !a.contains("world")) return null;
        return new Area(a.getString("world"), a.getInt("x1"), a.getInt("y1"), a.getInt("z1"),
                a.getInt("x2"), a.getInt("y2"), a.getInt("z2"));
    }

    private boolean inFfa(Player p) {
        Area a = area("ffa");
        return a != null && a.contains(p.getLocation());
    }

    private boolean inSpawn(Player p) {
        Area a = area("spawn");
        return a != null && a.contains(p.getLocation());
    }

    // ---------------------------------------------------------------- menus

    private ItemStack item(Material mat, String name, List<Component> lore) {
        ItemStack it = new ItemStack(mat);
        ItemMeta im = it.getItemMeta();
        im.displayName(c(name));
        im.lore(lore);
        it.setItemMeta(im);
        return it;
    }

    private List<Component> lore(String... lines) {
        List<Component> l = new ArrayList<>();
        for (String s : lines) l.add(c(s));
        return l;
    }

    private Menu newMenu(String type, int rows, String titleKey) {
        Menu menu = new Menu(type);
        menu.inv = Bukkit.createInventory(menu, rows * 9, c(m(titleKey)));
        return menu;
    }

    private void put(Menu menu, int slot, ItemStack it, String action) {
        menu.inv.setItem(slot, it);
        menu.actions.put(slot, action);
    }

    private void openTierMenu(Player p, String type) {
        int n = tiers.size();
        if (n == 0) { say(p, "no-tiers"); return; }
        int rows = n <= 7 ? 3 : Math.min(6, (n + 8) / 9 + 1);
        Menu menu = newMenu(type, rows, type.equals("duel_tier") ? "title-duel" : "title-tier");
        int i = 0;
        for (Tier t : tiers.values()) {
            int slot = n <= 7 ? 10 + i : i;
            if (slot >= rows * 9) break;
            List<Component> lore = new ArrayList<>();
            for (String l : t.lore()) lore.add(c(l));
            lore.add(c(m("click-select")));
            put(menu, slot, item(t.icon(), t.display(), lore), "tier:" + t.id());
            i++;
        }
        if (type.equals("duel_tier") && hasBots(p)) {
            put(menu, rows * 9 - 5, item(Material.BARRIER, m("btn-remove"), lore()), "do:remove");
        }
        p.openInventory(menu.inv);
    }

    private void openFfaMain(Player p) {
        Menu menu = newMenu("ffa_main", 3, "title-ffa");
        if (inFfa(p)) {
            put(menu, 11, item(Material.ARMOR_STAND, m("btn-spawn"), lore(m("click-select"))), "do:spawn");
        } else {
            put(menu, 11, item(Material.DIAMOND_SWORD, m("btn-duel"), lore(m("click-select"))), "do:duel");
        }
        put(menu, 15, item(Material.BARRIER, m("btn-remove"), lore(m("click-select"))), "do:remove");
        p.openInventory(menu.inv);
    }

    private void openKitMenu(Player p) {
        List<String> kits = getConfig().getStringList("kits");
        int rows = Math.min(6, Math.max(1, (kits.size() + 1 + 8) / 9));
        Menu menu = newMenu("kit", rows, "title-kit");
        put(menu, 0, item(Material.BARRIER, m("btn-nokit"), lore(m("click-select"))), "kit:-");
        int slot = 1;
        for (String k : kits) {
            if (slot >= rows * 9) break;
            put(menu, slot++, item(Material.CHEST, "&f" + k, lore(m("click-select"))), "kit:" + k);
        }
        p.openInventory(menu.inv);
    }

    private void openBehaviorMenu(Player p) {
        Menu menu = newMenu("behavior", 3, "title-behavior");
        put(menu, 11, item(Material.SHIELD, m("btn-passive"), lore(m("click-select"))), "beh:passive");
        put(menu, 15, item(Material.IRON_SWORD, m("btn-aggressive"), lore(m("click-select"))), "beh:aggressive");
        p.openInventory(menu.inv);
    }

    private void openRemoveMenu(Player p) {
        List<Bot> mine = new ArrayList<>();
        for (Bot b : bots.values()) if (b.owner.equals(p.getUniqueId())) mine.add(b);
        if (mine.isEmpty()) { p.closeInventory(); say(p, "no-bots"); return; }
        Menu menu = newMenu("remove", 6, "title-remove");
        int slot = 0;
        for (Bot b : mine) {
            if (slot >= 45) break;
            put(menu, slot++, item(Material.NAME_TAG, "&f" + plainName(b), lore(m("click-select"))), "rm:" + b.name);
        }
        put(menu, 49, item(Material.TNT, m("btn-remove-all"), lore(m("click-select"))), "rm:all");
        p.openInventory(menu.inv);
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Menu menu)) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p)) return;
        if (e.getClickedInventory() != e.getView().getTopInventory()) return;
        String act = menu.actions.get(e.getSlot());
        if (act == null) return;
        String type = menu.type;
        Bukkit.getScheduler().runTask(this, () -> handle(p, type, act));
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Menu) e.setCancelled(true);
    }

    private void handle(Player p, String type, String act) {
        if (act.equals("do:spawn")) {
            selection.put(p.getUniqueId(), new String[2]);
            if (!checkFfa(p)) return;
            if (getConfig().getStringList("kits").isEmpty()) openTierMenu(p, "ffa_tier");
            else openKitMenu(p);
        } else if (act.equals("do:duel")) {
            if (inFfa(p)) { p.closeInventory(); say(p, "duel-in-ffa"); }
            else openTierMenu(p, "duel_tier");
        } else if (act.equals("do:remove")) {
            openRemoveMenu(p);
        } else if (act.startsWith("kit:")) {
            String k = act.substring(4);
            selection.computeIfAbsent(p.getUniqueId(), x -> new String[2])[0] = k.equals("-") ? null : k;
            openTierMenu(p, "ffa_tier");
        } else if (act.startsWith("tier:")) {
            Tier t = tiers.get(act.substring(5));
            if (t == null) return;
            if (type.equals("duel_tier")) {
                startDuel(p, t);
            } else {
                selection.computeIfAbsent(p.getUniqueId(), x -> new String[2])[1] = t.id();
                openBehaviorMenu(p);
            }
        } else if (act.startsWith("beh:")) {
            spawnFfa(p, act.substring(4));
        } else if (act.startsWith("rm:")) {
            String n = act.substring(3);
            for (Bot b : new ArrayList<>(bots.values())) {
                if (!b.owner.equals(p.getUniqueId())) continue;
                if (n.equals("all") || b.name.equalsIgnoreCase(n)) removeBot(b);
            }
            openRemoveMenu(p);
        }
    }

    // ---------------------------------------------------------------- spawn pipeline

    private void spawnBot(Player owner, Tier tier, Kind kind, String kit, Consumer<Bot> ready) {
        int n = 1;
        String name;
        while (true) {
            name = tier.botName() + (n == 1 ? "" : String.valueOf(n));
            if (!bots.containsKey(key(name)) && Bukkit.getPlayerExact(name) == null) break;
            n++;
        }
        Bot b = new Bot(name, tier, n, owner.getUniqueId(), kind);
        b.kit = kit;
        bots.put(key(name), b);
        b.spawnLoc = spawnLocation(b, owner);
        boolean viaApi = spawnAt(name, b.spawnLoc);
        dbg("spawn bot " + name + " di " + where(b.spawnLoc) + " (API PvpBot: " + viaApi + ")");
        if (!viaApi) {
            // cadangan: spawn lewat console, world spawn dipindah sementara
            b.swapped = swapWorldSpawn(b.spawnLoc);
            console("spawn", b, owner);
        }
        awaitBot(b, ready, 40);
    }

    private void awaitBot(Bot b, Consumer<Bot> ready, int tries) {
        if (!bots.containsKey(key(b.name))) return;
        Player owner = Bukkit.getPlayer(b.owner);
        if (owner == null) { removeBot(b); return; }
        Player bp = Bukkit.getPlayerExact(b.name);
        if (bp != null) {
            releaseSpawn(b);
            setupBot(b, bp, owner);
            ready.accept(b);
            return;
        }
        if (tries <= 0) {
            say(owner, "spawn-failed");
            removeBot(b);
            return;
        }
        Bukkit.getScheduler().runTaskLater(this, () -> awaitBot(b, ready, tries - 1), 5L);
    }

    private void setupBot(Bot b, Player bp, Player owner) {
        Location spawn = b.spawnLoc != null ? b.spawnLoc : spawnLocation(b, owner);
        b.tpGuardUntil = System.currentTimeMillis() + 2500L;
        teleportBot(b, spawn);
        for (long d : new long[] {2L, 5L, 10L, 20L, 40L}) {
            Bukkit.getScheduler().runTaskLater(this, () -> teleportBot(b, spawn), d);
        }

        Scoreboard sb = Bukkit.getScoreboardManager().getMainScoreboard();
        b.team = "pb" + Integer.toHexString(key(b.name).hashCode());
        Team team = sb.getTeam(b.team);
        if (team == null) team = sb.registerNewTeam(b.team);
        team.prefix(c(m("bot-prefix")));
        team.suffix(c(m("bot-suffix", "tier", b.tier.id(), "n", String.valueOf(b.number))));
        team.addEntry(bp.getName());

        if (!b.tier.skin().isBlank()) console("skin-set", b, owner);
        console("skin-refresh", b, owner);
        clearOwner(b.name);
        applyDifficulty(b, false, false);
        if (b.tier.id().equals("LT3")) {
            // sama kayak PvpBotDifficulty: LT3 baru boleh pakai cobweb setelah 20 detik
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (!bots.containsKey(key(b.name))) return;
                b.webs = true;
                applyDifficulty(b, b.aggressive, true);
            }, 400L);
        }
        console("pause", b, owner);
    }

    private Location spawnLocation(Bot b, Player owner) {
        Location base = owner.getLocation();
        double extra = 1.5;
        if (b.kind == Kind.DUEL) {
            ConfigurationSection s = getConfig().getConfigurationSection("spawn-points.duel");
            if (s != null && s.contains("world") && Bukkit.getWorld(s.getString("world", "")) != null) {
                base = new Location(Bukkit.getWorld(s.getString("world", "")),
                        s.getDouble("x"), s.getDouble("y"), s.getDouble("z"),
                        (float) s.getDouble("yaw"), (float) s.getDouble("pitch"));
                extra = 0;
            }
        }
        double scatter = getConfig().getDouble("spawn-scatter", 2.0);
        ThreadLocalRandom r = ThreadLocalRandom.current();
        double ang = r.nextDouble() * Math.PI * 2;
        double dist = extra + scatter * Math.sqrt(r.nextDouble());
        return base.clone().add(Math.cos(ang) * dist, 0, Math.sin(ang) * dist);
    }

    /**
     * PPvPBot yang dijalankan dari console memunculkan bot di world spawn. Jadi world spawn
     * dipindah sementara ke titik yang kita mau, lalu dikembalikan begitu bot muncul.
     */
    private boolean swapWorldSpawn(Location target) {
        World w = Bukkit.getWorlds().get(0);
        if (target.getWorld() == null || !target.getWorld().equals(w)) return false;
        if (swapCount == 0) origSpawn = w.getSpawnLocation();
        swapCount++;
        w.setSpawnLocation(target);
        return true;
    }

    private void restoreWorldSpawn() {
        if (swapCount == 0) return;
        swapCount--;
        if (swapCount == 0 && origSpawn != null) {
            origSpawn.getWorld().setSpawnLocation(origSpawn);
            origSpawn = null;
        }
    }

    private void releaseSpawn(Bot b) {
        if (!b.swapped) return;
        b.swapped = false;
        restoreWorldSpawn();
    }

    private String where(Location l) {
        if (l == null || l.getWorld() == null) return "?";
        return l.getWorld().getName() + " " + l.getBlockX() + "," + l.getBlockY() + "," + l.getBlockZ();
    }

    /**
     * Dipanggil beberapa kali. Tiap percobaan ganti cara: teleport Bukkit, teleportAsync,
     * lalu command PPvPBot (/pvpbot tp). Berhenti kalau bot sudah di titik spawn.
     */
    private void teleportBot(Bot b, Location loc) {
        Player live = Bukkit.getPlayerExact(b.name);
        if (live == null || !bots.containsKey(key(b.name)) || loc.getWorld() == null) return;
        if (b.state == State.WAIT_ATTACK || b.state == State.FIGHTING || b.state == State.ENDING) return;

        Location cur = live.getLocation();
        if (cur.getWorld() != null && cur.getWorld().equals(loc.getWorld()) && cur.distanceSquared(loc) < 25) {
            dbg("bot " + b.name + " sudah di titik spawn (" + where(cur) + ")");
            return;
        }
        int method = b.tpAttempt++ % 3;
        dbg("bot " + b.name + " sekarang di " + where(cur) + ", target " + where(loc) + ", cara " + method);
        b.ignoreTp = true;
        try {
            switch (method) {
                case 0 -> dbg("teleport -> " + live.teleport(loc));
                case 1 -> live.teleportAsync(loc).thenAccept(ok -> dbg("teleportAsync -> " + ok));
                default -> {
                    String tpl = getConfig().getString("commands.tp", "pvpbot tp {bot} {x} {y} {z}");
                    if (!tpl.isBlank()) {
                        String cmd = tpl.replace("{bot}", b.name)
                                .replace("{x}", String.format(java.util.Locale.ROOT, "%.1f", loc.getX()))
                                .replace("{y}", String.format(java.util.Locale.ROOT, "%.1f", loc.getY()))
                                .replace("{z}", String.format(java.util.Locale.ROOT, "%.1f", loc.getZ()));
                        dbg("console: " + cmd);
                        run(cmd);
                    }
                }
            }
        } finally {
            b.ignoreTp = false;
        }
    }

    private void removeBot(Bot b) {
        if (bots.remove(key(b.name)) == null) return;
        releaseSpawn(b);
        console("remove", b, Bukkit.getPlayer(b.owner));
        if (b.team != null) {
            Team t = Bukkit.getScoreboardManager().getMainScoreboard().getTeam(b.team);
            if (t != null) t.unregister();
        }
    }

    // ---------------------------------------------------------------- duel

    private void startDuel(Player p, Tier t) {
        if (inFfa(p)) { say(p, "duel-in-ffa"); return; }
        long now = System.currentTimeMillis();
        long until = cooldowns.getOrDefault(p.getUniqueId(), 0L);
        if (now < until) {
            say(p, "cooldown", "s", String.valueOf((until - now) / 1000 + 1));
            return;
        }
        for (Bot b : bots.values()) {
            if (b.owner.equals(p.getUniqueId()) && b.kind == Kind.DUEL) { say(p, "duel-active"); return; }
        }
        cooldowns.put(p.getUniqueId(), now + getConfig().getLong("duel.cooldown-seconds", 3) * 1000L);
        p.closeInventory();

        spawnBot(p, t, Kind.DUEL, null, b -> {
            Player o = Bukkit.getPlayer(b.owner);
            if (o == null) { removeBot(b); return; }
            b.state = State.INVITING;
            b.deadline = System.currentTimeMillis() + getConfig().getLong("duel.invite-timeout-seconds", 60) * 1000L;
            String cmd = fmt(getConfig().getString("commands.challenge", "duel {bot}"), b, o);
            dbg("challenge: " + cmd);
            Bukkit.dispatchCommand(o, cmd);
        });
    }

    @EventHandler
    public void onTeleport(PlayerTeleportEvent e) {
        Bot b = find(e.getPlayer());
        if (b == null || b.kind != Kind.DUEL || b.state != State.INVITING) return;
        if (b.ignoreTp || System.currentTimeMillis() < b.tpGuardUntil) return;
        b.state = State.WAIT_ATTACK;
        b.attackAt = System.currentTimeMillis() + getConfig().getLong("duel.attack-delay-ticks", 100) * 50L;
        dbg("duel started (teleport by " + e.getPlayer().getName() + ") for bot " + b.name);
    }

    private void endDuel(Bot b, String why) {
        if (b.kind != Kind.DUEL) return;
        if (b.state != State.FIGHTING && b.state != State.WAIT_ATTACK) return;
        b.state = State.ENDING;
        b.removeAt = System.currentTimeMillis() + getConfig().getLong("duel.remove-delay-ticks", 60) * 50L;
        dbg("duel ended: " + why + " bot=" + b.name);
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        Bot b = find(e.getEntity());
        if (b != null) endDuel(b, "death " + e.getEntity().getName());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        Bot b = find(p);
        if (b == null || b.state != State.FIGHTING) return;
        if (p.getHealth() - e.getFinalDamage() <= 0) endDuel(b, "fatal damage " + p.getName());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        for (Bot b : new ArrayList<>(bots.values())) {
            if (b.owner.equals(p.getUniqueId()) || b.name.equalsIgnoreCase(p.getName())) removeBot(b);
        }
        selection.remove(p.getUniqueId());
        cooldowns.remove(p.getUniqueId());
    }

    // ---------------------------------------------------------------- ffa

    private boolean checkFfa(Player p) {
        if (!inFfa(p)) { p.closeInventory(); say(p, "not-in-ffa"); return false; }
        if (inSpawn(p)) { p.closeInventory(); say(p, "in-spawn-zone"); return false; }
        int max = getConfig().getInt("ffa.max-bots-per-player", 0);
        if (max > 0) {
            int count = 0;
            for (Bot b : bots.values()) if (b.owner.equals(p.getUniqueId()) && b.kind == Kind.FFA) count++;
            if (count >= max) { p.closeInventory(); say(p, "limit", "max", String.valueOf(max)); return false; }
        }
        return true;
    }

    private void spawnFfa(Player p, String behavior) {
        String[] sel = selection.getOrDefault(p.getUniqueId(), new String[2]);
        Tier t = sel[1] == null ? null : tiers.get(sel[1]);
        if (t == null) { p.closeInventory(); return; }
        if (!checkFfa(p)) return;
        p.closeInventory();
        boolean aggressive = behavior.equals("aggressive");

        spawnBot(p, t, Kind.FFA, sel[0], b -> {
            Player o = Bukkit.getPlayer(b.owner);
            if (o == null) { removeBot(b); return; }
            b.state = State.IDLE;
            int min = getConfig().getInt("ffa.lifetime-min-minutes", 30);
            int max = getConfig().getInt("ffa.lifetime-max-minutes", 60);
            int mins = max <= min ? min : ThreadLocalRandom.current().nextInt(min, max + 1);
            b.expireAt = System.currentTimeMillis() + mins * 60_000L;
            if (b.kit != null) console("kit-give", b, o);
            if (aggressive) {
                b.aggressive = true;
                applyDifficulty(b, true, b.webs);
                console("resume", b, o);
                console("attack", b, o);
            }
            say(o, "spawned", "bot", plainName(b), "minutes", String.valueOf(mins));
        });
    }

    // ---------------------------------------------------------------- janitor (tiap 0,5 detik)

    private void tick() {
        long now = System.currentTimeMillis();
        for (Bot b : new ArrayList<>(bots.values())) {
            if (b.state == State.SPAWNING) continue;
            Player o = Bukkit.getPlayer(b.owner);
            Player bp = Bukkit.getPlayerExact(b.name);
            if (o == null || bp == null) { removeBot(b); continue; }

            if (b.kind == Kind.FFA) {
                if (now >= b.expireAt || !inFfa(o)) removeBot(b);
                continue;
            }
            switch (b.state) {
                case INVITING -> {
                    if (now > b.deadline) {
                        say(o, "invite-timeout");
                        removeBot(b);
                    } else {
                        if (b.tries++ % 2 == 0) {
                            String sudo = getConfig().getString("commands.accept-console", "sudo {bot} duel accept {player}");
                            if (!sudo.isBlank()) {
                                String cmd = fmt(sudo, b, o);
                                if (b.tries % 20 == 1) dbg("accept (console): " + cmd + " percobaan " + b.tries);
                                run(cmd);
                            } else {
                                boolean ok = Bukkit.dispatchCommand(bp, fmt(getConfig().getString("commands.accept", "duel accept {player}"), b, o));
                                if (b.tries % 20 == 1) dbg("accept as " + b.name + " -> " + ok + " percobaan " + b.tries);
                            }
                        }
                    }
                }
                case WAIT_ATTACK -> {
                    if (now >= b.attackAt) {
                        b.aggressive = true;
                        applyDifficulty(b, true, b.webs);
                        console("resume", b, o);
                        console("attack", b, o);
                        b.state = State.FIGHTING;
                        b.deadline = now + getConfig().getLong("duel.max-duration-minutes", 15) * 60_000L;
                    }
                }
                case FIGHTING -> { if (now > b.deadline) removeBot(b); }
                case ENDING -> { if (now >= b.removeAt) removeBot(b); }
                default -> { }
            }
        }
    }

    // ---------------------------------------------------------------- commands

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        if (cmd.getName().equalsIgnoreCase("practice")) {
            if (!(s instanceof Player p)) { s.sendMessage("Cuma buat pemain."); return true; }
            openFfaMain(p);
            return true;
        }

        if (!s.hasPermission("practice.admin")) { say(s, "no-perm"); return true; }
        if (a.length == 0) { say(s, "usage"); return true; }

        switch (a[0].toLowerCase()) {
            case "reload" -> {
                reloadConfig();
                loadTiers();
                say(s, "reloaded");
            }
            case "pos1", "pos2" -> {
                if (!(s instanceof Player p)) { s.sendMessage("Cuma buat pemain."); return true; }
                boolean first = a[0].equalsIgnoreCase("pos1");
                (first ? pos1 : pos2).put(p.getUniqueId(), p.getLocation().getBlock().getLocation());
                say(s, "pos-set", "n", first ? "1" : "2");
            }
            case "setarea" -> {
                if (!(s instanceof Player p)) { s.sendMessage("Cuma buat pemain."); return true; }
                if (a.length < 2 || !(a[1].equalsIgnoreCase("ffa") || a[1].equalsIgnoreCase("spawn"))) {
                    say(s, "usage");
                    return true;
                }
                Location l1 = pos1.get(p.getUniqueId());
                Location l2 = pos2.get(p.getUniqueId());
                if (l1 == null || l2 == null || l1.getWorld() == null || !l1.getWorld().equals(l2.getWorld())) {
                    say(s, "need-pos");
                    return true;
                }
                String path = "areas." + a[1].toLowerCase();
                getConfig().set(path + ".world", l1.getWorld().getName());
                getConfig().set(path + ".x1", l1.getBlockX());
                getConfig().set(path + ".y1", l1.getBlockY());
                getConfig().set(path + ".z1", l1.getBlockZ());
                getConfig().set(path + ".x2", l2.getBlockX());
                getConfig().set(path + ".y2", l2.getBlockY());
                getConfig().set(path + ".z2", l2.getBlockZ());
                saveConfig();
                say(s, "area-set", "name", a[1].toLowerCase());
            }
            case "setspawn" -> {
                if (!(s instanceof Player p)) { s.sendMessage("Cuma buat pemain."); return true; }
                if (a.length < 2 || !a[1].equalsIgnoreCase("duel")) { say(s, "usage"); return true; }
                Location l = p.getLocation();
                String path = "spawn-points.duel";
                getConfig().set(path + ".world", l.getWorld().getName());
                getConfig().set(path + ".x", l.getX());
                getConfig().set(path + ".y", l.getY());
                getConfig().set(path + ".z", l.getZ());
                getConfig().set(path + ".yaw", l.getYaw());
                getConfig().set(path + ".pitch", l.getPitch());
                saveConfig();
                say(s, "spawn-set");
            }
            default -> say(s, "usage");
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String label, String[] a) {
        if (!cmd.getName().equalsIgnoreCase("pbot") || !s.hasPermission("practice.admin")) return List.of();
        if (a.length == 1) return List.of("pos1", "pos2", "setarea", "setspawn", "reload");
        if (a.length == 2 && a[0].equalsIgnoreCase("setarea")) return List.of("ffa", "spawn");
        if (a.length == 2 && a[0].equalsIgnoreCase("setspawn")) return List.of("duel");
        return List.of();
    }
}
