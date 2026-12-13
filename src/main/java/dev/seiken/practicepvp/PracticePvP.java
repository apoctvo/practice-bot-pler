package dev.seiken.practicepvp;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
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
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

import java.io.File;
import java.io.IOException;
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
                        List<String> lore, String preset, Map<String, Object> values,
                        String prefix, String suffix) {}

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
        long lastAttack;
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
        String data;

        Menu(String type) { this.type = type; }

        @Override
        public Inventory getInventory() { return inv; }
    }

    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();
    // teks cadangan kalau key belum ada di config.yml lama
    private static final Map<String, String> DEFAULTS = Map.of(
            "btn-duel", "&bDuel with Bot",
            "duel-in-ffa", "&cDuel nggak bisa dimulai dari area FFA.",
            "title-editor", "&8Editor Bot",
            "title-ed-tier", "&8Edit Tier",
            "title-ed-diff", "&8Edit Difficulty",
            "title-ed-kits", "&8Kit FFA",
            "title-ed-clone", "&8Salin dari tier",
            "title-ed-kit", "&8Edit Kit");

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
        getLogger().info("Build 11: bot nyamperin lawan (attack diulang), editor bot, spawn aman, skin URL, kit FFA");
        loadTiers();
        loadKits();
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
                    t.getString("display", "&f" + id), t.getStringList("lore"), preset, values,
                    t.getString("prefix", ""), t.getString("suffix", "")));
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
        List<String> kits = kitNames();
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
        if (!(e.getWhoClicked() instanceof Player p)) return;
        boolean top = e.getClickedInventory() == e.getView().getTopInventory();
        if (menu.type.equals("kit_edit")) {
            if (top) {
                int sl = e.getSlot();
                if (sl >= 45 || (sl >= 5 && sl <= 8)) {
                    e.setCancelled(true);
                    String kact = menu.actions.get(sl);
                    if (kact != null) Bukkit.getScheduler().runTask(this, () -> kitEditAction(p, menu, kact));
                }
            }
            return;
        }
        e.setCancelled(true);
        if (!top) return;
        String act = menu.actions.get(e.getSlot());
        if (act == null) return;
        ClickType click = e.getClick();
        String type = menu.type;
        Bukkit.getScheduler().runTask(this, () -> {
            if (type.startsWith("ed_")) editorClick(p, menu, act, click);
            else handle(p, type, act);
        });
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Menu menu)) return;
        if (!menu.type.equals("kit_edit")) { e.setCancelled(true); return; }
        int size = e.getView().getTopInventory().getSize();
        for (int raw : e.getRawSlots()) {
            if (raw < size && (raw >= 45 || (raw >= 5 && raw <= 8))) { e.setCancelled(true); return; }
        }
    }

    private void handle(Player p, String type, String act) {
        if (act.equals("do:spawn")) {
            selection.put(p.getUniqueId(), new String[2]);
            if (!checkFfa(p)) return;
            if (kitNames().isEmpty()) openTierMenu(p, "ffa_tier");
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
        String pre = b.tier.prefix().isBlank() ? m("bot-prefix") : b.tier.prefix();
        String suf = b.tier.suffix().isBlank() ? m("bot-suffix") : b.tier.suffix();
        suf = suf.replace("{tier}", b.tier.id()).replace("{n}", String.valueOf(b.number));
        team.prefix(c(pre));
        team.suffix(c(suf));
        team.addEntry(bp.getName());

        applySkin(b, owner);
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
        return safeSpot(base.clone().add(Math.cos(ang) * dist, 0, Math.sin(ang) * dist));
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
            if (b.kit != null && !applySavedKit(b)) console("kit-give", b, o);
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
                        b.lastAttack = now;
                        b.state = State.FIGHTING;
                        b.deadline = now + getConfig().getLong("duel.max-duration-minutes", 15) * 60_000L;
                    }
                }
                case FIGHTING -> {
                    if (now > b.deadline) {
                        removeBot(b);
                    } else if (now - b.lastAttack >= getConfig().getLong("duel.reattack-interval-seconds", 3) * 1000L) {
                        // bot jauh dari lawannya: kirim ulang perintah nyerang biar dia nyamperin, bukan nunggu
                        double dist = getConfig().getDouble("duel.reattack-distance", 6.0);
                        Location bl = bp.getLocation();
                        Location ol = o.getLocation();
                        boolean far = bl.getWorld() == null || !bl.getWorld().equals(ol.getWorld())
                                || bl.distanceSquared(ol) > dist * dist;
                        if (far) {
                            b.lastAttack = now;
                            dbg("bot " + b.name + " jauh dari " + o.getName() + ", kirim ulang attack");
                            console("attack", b, o);
                            console("chase", b, o);
                        }
                    }
                }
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
            case "editor" -> {
                if (!(s instanceof Player p)) { s.sendMessage("Cuma buat pemain."); return true; }
                openEditor(p);
            }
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
        if (a.length == 1) return List.of("editor", "pos1", "pos2", "setarea", "setspawn", "reload");
        if (a.length == 2 && a[0].equalsIgnoreCase("setarea")) return List.of("ffa", "spawn");
        if (a.length == 2 && a[0].equalsIgnoreCase("setspawn")) return List.of("duel");
        return List.of();
    }

    // ================================================================ skin, kit, spawn aman

    private void applySkin(Bot b, Player owner) {
        String sk = b.tier.skin();
        if (sk == null || sk.isBlank()) return;
        boolean url = sk.regionMatches(true, 0, "http", 0, 4);
        String tpl = getConfig().getString(url ? "commands.skin-apply-url" : "commands.skin-apply-name",
                url ? "skin set \"{skin}\" {bot}" : "skin set {skin} {bot}");
        if (tpl.isBlank()) return;
        String cmd = fmt(tpl, b, owner);
        dbg("skin: " + cmd);
        run(cmd);
        console("skin-refresh", b, owner);
    }

    private File kitFile() { return new File(getDataFolder(), "kits.yml"); }

    private void loadKits() { kitCfg = YamlConfiguration.loadConfiguration(kitFile()); }

    private void saveKits() {
        try {
            kitCfg.save(kitFile());
        } catch (IOException e) {
            getLogger().warning("kits.yml gagal disimpan: " + e.getMessage());
        }
    }

    private List<String> kitNames() {
        List<String> out = new ArrayList<>();
        ConfigurationSection ks = kitCfg.getConfigurationSection("kits");
        if (ks != null) out.addAll(ks.getKeys(false));
        for (String k : getConfig().getStringList("kits")) if (!out.contains(k)) out.add(k);
        return out;
    }

    private boolean applySavedKit(Bot b) {
        ConfigurationSection ks = kitCfg.getConfigurationSection("kits." + b.kit);
        Player bp = Bukkit.getPlayerExact(b.name);
        if (ks == null || bp == null) return false;
        PlayerInventory inv = bp.getInventory();
        inv.clear();
        for (String key : ks.getKeys(false)) {
            try {
                int idx = Integer.parseInt(key);
                ItemStack it = ks.getItemStack(key);
                if (it != null) inv.setItem(idx, it);
            } catch (NumberFormatException ignored) {
                // lewati
            }
        }
        dbg("kit " + b.kit + " dipasang ke " + b.name);
        return true;
    }

    private static final java.util.Set<Material> HAZARD = java.util.EnumSet.of(
            Material.LAVA, Material.MAGMA_BLOCK, Material.CACTUS, Material.FIRE, Material.SOUL_FIRE,
            Material.CAMPFIRE, Material.SOUL_CAMPFIRE, Material.SWEET_BERRY_BUSH, Material.POWDER_SNOW,
            Material.WITHER_ROSE);

    private boolean safeAt(World w, int x, int y, int z) {
        if (y < w.getMinHeight() + 1 || y > w.getMaxHeight() - 2) return false;
        Block feet = w.getBlockAt(x, y, z);
        Block head = w.getBlockAt(x, y + 1, z);
        Block below = w.getBlockAt(x, y - 1, z);
        if (!feet.isPassable() || feet.isLiquid() || HAZARD.contains(feet.getType())) return false;
        if (!head.isPassable() || head.isLiquid() || HAZARD.contains(head.getType())) return false;
        return below.getType().isSolid() && !HAZARD.contains(below.getType());
    }

    /** Cari titik terdekat yang aman (bukan di dalam block, bukan lava/air) di sekitar lokasi. */
    private Location safeSpot(Location base) {
        World w = base.getWorld();
        if (w == null) return base;
        int bx = base.getBlockX();
        int by = base.getBlockY();
        int bz = base.getBlockZ();
        int[] dys = {0, 1, -1, 2, -2, 3, -3, 4, -4};
        for (int r = 0; r <= 4; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    for (int dy : dys) {
                        if (safeAt(w, bx + dx, by + dy, bz + dz)) {
                            return new Location(w, bx + dx + 0.5, by + dy, bz + dz + 0.5, base.getYaw(), base.getPitch());
                        }
                    }
                }
            }
        }
        dbg("nggak nemu titik aman dekat " + where(base) + ", pakai titik asli");
        return base;
    }

    // ================================================================ EDITOR (/pbot editor)

    private YamlConfiguration kitCfg = new YamlConfiguration();
    private final Map<UUID, Consumer<String>> prompts = new java.util.concurrent.ConcurrentHashMap<>();

    private static final class Knob {
        final String key;
        final String label;
        final double min;
        final double max;
        final double step;

        Knob(String key, String label, double min, double max, double step) {
            this.key = key;
            this.label = label;
            this.min = min;
            this.max = max;
            this.step = step;
        }
    }

    private static final List<Knob> KNOBS = List.of(
            new Knob("miss-chance", "Miss chance (%)", 0, 100, 5),
            new Knob("mistake-chance", "Mistake chance (%)", 0, 100, 5),
            new Knob("reaction-ticks", "Reaction (tick)", 0, 200, 5),
            new Knob("attack-cooldown", "Attack cooldown (tick)", 0, 40, 1),
            new Knob("turn-speed", "Turn speed", 1, 360, 5),
            new Knob("aim", "Aim", 0, 100, 5),
            new Knob("tracking", "Tracking", 0, 100, 5),
            new Knob("skill", "Skill", 0, 100, 5),
            new Knob("reaction", "Reaction skill", 0, 100, 5),
            new Knob("technique", "Technique", 0, 100, 5),
            new Knob("crit-timing", "Crit timing", 0, 100, 5),
            new Knob("clutch", "Clutch", 0, 100, 5),
            new Knob("shield-disable-chance", "Shield disable chance", 0, 100, 5),
            new Knob("special-weapon-melee-chance", "Special weapon chance", 0, 100, 5),
            new Knob("speed", "Speed", 0.1, 3.0, 0.1),
            new Knob("cobweb-range", "Cobweb range", 0, 6.0, 0.5));

    private static final List<String> PRESETS = List.of("easy", "medium", "hard", "expert", "professional", "perfect");

    private void tell(Player p, String text) {
        p.sendMessage(c(m("prefix") + text));
    }

    private String fmtNum(double d) {
        return d == Math.floor(d) ? String.valueOf((long) d) : String.valueOf(d);
    }

    private void prompt(Player p, String text, Consumer<String> done) {
        p.closeInventory();
        prompts.put(p.getUniqueId(), done);
        tell(p, text + " &8(ketik &7batal&8 untuk membatalkan)");
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChat(AsyncChatEvent e) {
        Player p = e.getPlayer();
        Consumer<String> done = prompts.remove(p.getUniqueId());
        if (done == null) return;
        e.setCancelled(true);
        String text = PlainTextComponentSerializer.plainText().serialize(e.message()).trim();
        Bukkit.getScheduler().runTask(this, () -> {
            if (text.equalsIgnoreCase("batal")) tell(p, "Dibatalkan.");
            else done.accept(text);
        });
    }

    private String validName(String n, String exceptTier) {
        if (!n.matches("[A-Za-z0-9_]{3,14}")) return "Nama harus 3-14 karakter: huruf, angka, atau _.";
        for (Tier t : tiers.values()) {
            if (!t.id().equals(exceptTier) && t.botName().equalsIgnoreCase(n)) return "Nama itu dipakai tier " + t.id() + ".";
        }
        if (Bukkit.getPlayerExact(n) != null) return "Nama itu lagi dipakai pemain.";
        return null;
    }

    private void setTier(String id, String field, Object value) {
        getConfig().set("tiers." + id + "." + field, value);
        saveConfig();
        loadTiers();
    }

    private void openEditor(Player p) {
        Menu menu = newMenu("ed_main", 6, "title-editor");
        int slot = 0;
        for (Tier t : tiers.values()) {
            if (slot >= 45) break;
            put(menu, slot++, item(t.icon(), t.display(),
                    lore("&7Nama: &f" + t.botName(), "&7Preset: &f" + t.preset(), "&eKlik untuk edit")), "ed:tier:" + t.id());
        }
        put(menu, 45, item(Material.EMERALD, "&a+ Tier baru", lore("&7Pilih tier yang disalin", "&eKlik")), "ed:new");
        put(menu, 49, item(Material.CHEST, "&bKit FFA", lore("&eKlik untuk edit kit")), "ed:kits");
        put(menu, 53, item(Material.BARRIER, "&cTutup", lore()), "close");
        p.openInventory(menu.inv);
    }

    private void openTierEditor(Player p, String id) {
        Tier t = tiers.get(id);
        if (t == null) { openEditor(p); return; }
        Menu menu = newMenu("ed_tier", 4, "title-ed-tier");
        menu.data = id;
        put(menu, 10, item(Material.NAME_TAG, "&fNama", lore("&7Sekarang: &f" + t.botName(), "&eKlik untuk ganti")), "ed:name");
        put(menu, 11, item(Material.PAPER, "&fPrefix", lore("&7Sekarang: &f" + (t.prefix().isBlank() ? "(bawaan)" : t.prefix()),
                "&eKlik untuk ganti")), "ed:prefix");
        put(menu, 12, item(Material.PAPER, "&fSuffix", lore("&7Sekarang: &f" + (t.suffix().isBlank() ? "(bawaan)" : t.suffix()),
                "&7Bisa pakai {tier} dan {n}", "&eKlik untuk ganti")), "ed:suffix");
        put(menu, 13, item(Material.PLAYER_HEAD, "&fSkin", lore("&7Sekarang: &f" + (t.skin().isBlank() ? "(kosong)" : t.skin()),
                "&7Nama skin SkinsRestorer atau link png", "&eKlik untuk ganti")), "ed:skin");
        put(menu, 14, item(Material.DIAMOND_SWORD, "&fDifficulty", lore("&7Preset: &f" + t.preset(), "&eKlik untuk edit")), "ed:diff");
        put(menu, 16, item(Material.BARRIER, "&cHapus tier", lore("&7Shift + klik untuk menghapus")), "ed:del");
        put(menu, 31, item(Material.ARROW, "&7Kembali", lore()), "ed:main");
        p.openInventory(menu.inv);
    }

    private void openDiffEditor(Player p, String id) {
        Tier t = tiers.get(id);
        if (t == null) { openEditor(p); return; }
        Menu menu = newMenu("ed_diff", 6, "title-ed-diff");
        menu.data = id;
        put(menu, 4, item(Material.BOOK, "&fPreset: &e" + t.preset(),
                lore("&7Klik untuk ganti preset", "&7(dasar semua setelan bot)")), "ed:preset");
        int slot = 9;
        for (Knob k : KNOBS) {
            Object cur = t.values().get(k.key);
            String val = cur == null ? "(preset)" : String.valueOf(cur);
            put(menu, slot++, item(Material.COMPARATOR, "&f" + k.label,
                    lore("&7Nilai: &e" + val, "&7Klik kiri: +" + fmtNum(k.step), "&7Klik kanan: -" + fmtNum(k.step), "&7Shift: x5")),
                    "ed:set:" + k.key);
        }
        put(menu, 45, item(Material.ARROW, "&7Kembali", lore()), "ed:backtier");
        p.openInventory(menu.inv);
    }

    private void adjust(Player p, String id, String key, ClickType click) {
        Tier t = tiers.get(id);
        Knob kn = null;
        for (Knob k : KNOBS) if (k.key.equals(key)) kn = k;
        if (t == null || kn == null) return;
        int dir = 0;
        if (click == ClickType.LEFT || click == ClickType.SHIFT_LEFT) dir = 1;
        if (click == ClickType.RIGHT || click == ClickType.SHIFT_RIGHT) dir = -1;
        if (dir == 0) return;
        double mult = click.isShiftClick() ? 5 : 1;
        Object cur = t.values().get(key);
        double base = cur instanceof Number num ? num.doubleValue() : kn.min;
        double next = Math.max(kn.min, Math.min(kn.max, base + dir * kn.step * mult));
        Object store;
        if (cur instanceof Double || kn.step < 1) store = Math.round(next * 100.0) / 100.0;
        else store = (int) Math.round(next);
        setTier(id, "override." + key, store);
        openDiffEditor(p, id);
    }

    private void openCloneMenu(Player p) {
        Menu menu = newMenu("ed_clone", 6, "title-ed-clone");
        int slot = 0;
        for (Tier t : tiers.values()) {
            if (slot >= 45) break;
            put(menu, slot++, item(t.icon(), t.display(), lore("&eKlik untuk menyalin tier ini")), "ed:clone:" + t.id());
        }
        put(menu, 49, item(Material.ARROW, "&7Kembali", lore()), "ed:main");
        p.openInventory(menu.inv);
    }

    private void createTier(Player p, String src, String nid) {
        Tier s = tiers.get(src);
        if (s == null) { openEditor(p); return; }
        if (!nid.matches("[A-Z0-9]{2,6}")) { tell(p, "&cID harus 2-6 huruf atau angka."); openEditor(p); return; }
        if (tiers.containsKey(nid)) { tell(p, "&cID itu sudah ada."); openEditor(p); return; }
        String nm = "Bot" + nid;
        String err = validName(nm, null);
        if (err != null) { tell(p, "&c" + err); openEditor(p); return; }
        String path = "tiers." + nid;
        getConfig().set(path + ".name", nm);
        getConfig().set(path + ".skin", s.skin());
        getConfig().set(path + ".icon", s.icon().name());
        getConfig().set(path + ".display", "&f" + nid);
        getConfig().set(path + ".lore", s.lore());
        getConfig().set(path + ".preset", s.preset());
        if (!s.prefix().isBlank()) getConfig().set(path + ".prefix", s.prefix());
        if (!s.suffix().isBlank()) getConfig().set(path + ".suffix", s.suffix());
        for (Map.Entry<String, Object> en : s.values().entrySet()) {
            getConfig().set(path + ".override." + en.getKey(), en.getValue());
        }
        saveConfig();
        loadTiers();
        openTierEditor(p, nid);
    }

    private void openKitList(Player p) {
        Menu menu = newMenu("ed_kits", 6, "title-ed-kits");
        ConfigurationSection ks = kitCfg.getConfigurationSection("kits");
        int slot = 0;
        if (ks != null) {
            for (String k : ks.getKeys(false)) {
                if (slot >= 45) break;
                put(menu, slot++, item(Material.CHEST, "&f" + k, lore("&eKlik: edit", "&7Shift + klik kanan: hapus")), "ed:kit:" + k);
            }
        }
        put(menu, 45, item(Material.ARROW, "&7Kembali", lore()), "ed:main");
        put(menu, 49, item(Material.EMERALD, "&a+ Kit baru", lore("&eKlik")), "ed:kitnew");
        p.openInventory(menu.inv);
    }

    // posisi di editor kit <-> index inventory pemain
    private int guiSlot(int idx) {
        if (idx == 39) return 0;
        if (idx == 38) return 1;
        if (idx == 37) return 2;
        if (idx == 36) return 3;
        if (idx == 40) return 4;
        if (idx >= 9 && idx <= 35) return idx;
        if (idx >= 0 && idx <= 8) return 36 + idx;
        return -1;
    }

    private int invIndex(int g) {
        if (g == 0) return 39;
        if (g == 1) return 38;
        if (g == 2) return 37;
        if (g == 3) return 36;
        if (g == 4) return 40;
        if (g >= 9 && g <= 35) return g;
        if (g >= 36 && g <= 44) return g - 36;
        return -1;
    }

    private void openKitEditor(Player p, String name) {
        Menu menu = newMenu("kit_edit", 6, "title-ed-kit");
        menu.data = name;
        ConfigurationSection ks = kitCfg.getConfigurationSection("kits." + name);
        if (ks != null) {
            for (String key : ks.getKeys(false)) {
                try {
                    int g = guiSlot(Integer.parseInt(key));
                    ItemStack it = ks.getItemStack(key);
                    if (g >= 0 && it != null) menu.inv.setItem(g, it);
                } catch (NumberFormatException ignored) {
                    // lewati
                }
            }
        }
        ItemStack filler = item(Material.GRAY_STAINED_GLASS_PANE, " ", lore());
        for (int sl = 5; sl <= 8; sl++) menu.inv.setItem(sl, filler);
        for (int sl = 45; sl <= 53; sl++) menu.inv.setItem(sl, filler);
        put(menu, 45, item(Material.LIME_CONCRETE, "&aSimpan", lore("&7Simpan kit &f" + name)), "kit:save");
        put(menu, 47, item(Material.HOPPER, "&eAmbil dari inventory-ku", lore("&7Salin isi inventory kamu ke sini")), "kit:import");
        put(menu, 49, item(Material.TNT, "&cKosongkan", lore()), "kit:clear");
        put(menu, 53, item(Material.BARRIER, "&cBatal", lore()), "close");
        p.openInventory(menu.inv);
        tell(p, "Susun item di editor: baris atas = helm, chestplate, legging, boots, offhand. Lalu klik Simpan.");
    }

    private void kitEditAction(Player p, Menu menu, String act) {
        if (!p.hasPermission("practice.admin")) { p.closeInventory(); return; }
        String name = menu.data;
        switch (act) {
            case "close" -> p.closeInventory();
            case "kit:clear" -> {
                for (int g = 0; g < 45; g++) if (invIndex(g) >= 0) menu.inv.setItem(g, null);
            }
            case "kit:import" -> {
                for (int idx = 0; idx <= 40; idx++) {
                    int g = guiSlot(idx);
                    if (g < 0) continue;
                    ItemStack it = p.getInventory().getItem(idx);
                    menu.inv.setItem(g, it == null ? null : it.clone());
                }
            }
            case "kit:save" -> {
                kitCfg.set("kits." + name, null);
                int count = 0;
                for (int g = 0; g < 45; g++) {
                    int idx = invIndex(g);
                    if (idx < 0) continue;
                    ItemStack it = menu.inv.getItem(g);
                    if (it != null && it.getType() != Material.AIR) {
                        kitCfg.set("kits." + name + "." + idx, it);
                        count++;
                    }
                }
                saveKits();
                p.closeInventory();
                tell(p, count == 0 ? "&cKit kosong, nggak disimpan." : "Kit &f" + name + "&7 disimpan (" + count + " item).");
            }
            default -> { }
        }
    }

    private void editorClick(Player p, Menu menu, String act, ClickType click) {
        if (!p.hasPermission("practice.admin")) { say(p, "no-perm"); p.closeInventory(); return; }
        String id = menu.data;
        if (act.equals("close")) {
            p.closeInventory();
        } else if (act.equals("ed:main")) {
            openEditor(p);
        } else if (act.startsWith("ed:tier:")) {
            openTierEditor(p, act.substring(8));
        } else if (act.equals("ed:backtier")) {
            openTierEditor(p, id);
        } else if (act.equals("ed:diff")) {
            openDiffEditor(p, id);
        } else if (act.equals("ed:preset")) {
            Tier t = tiers.get(id);
            if (t == null) return;
            String next = PRESETS.get((PRESETS.indexOf(t.preset()) + 1) % PRESETS.size());
            setTier(id, "preset", next);
            openDiffEditor(p, id);
        } else if (act.startsWith("ed:set:")) {
            adjust(p, id, act.substring(7), click);
        } else if (act.equals("ed:name")) {
            prompt(p, "Ketik nama bot baru untuk " + id + " (3-14 karakter)", text -> {
                String err = validName(text, id);
                if (err != null) tell(p, "&c" + err);
                else setTier(id, "name", text);
                openTierEditor(p, id);
            });
        } else if (act.equals("ed:prefix") || act.equals("ed:suffix")) {
            String field = act.equals("ed:prefix") ? "prefix" : "suffix";
            prompt(p, "Ketik " + field + " baru (boleh pakai & warna, ketik - untuk reset ke bawaan)", text -> {
                setTier(id, field, text.equals("-") ? null : text);
                openTierEditor(p, id);
            });
        } else if (act.equals("ed:skin")) {
            prompt(p, "Ketik nama skin SkinsRestorer atau link png (ketik - untuk mengosongkan)", text -> {
                setTier(id, "skin", text.equals("-") ? "" : text);
                openTierEditor(p, id);
            });
        } else if (act.equals("ed:del")) {
            if (!click.isShiftClick()) { tell(p, "Shift + klik untuk menghapus tier."); return; }
            if (tiers.size() <= 1) { tell(p, "&cMinimal harus ada satu tier."); return; }
            for (Bot b : bots.values()) {
                if (b.tier.id().equals(id)) { tell(p, "&cMasih ada bot aktif dari tier ini."); return; }
            }
            getConfig().set("tiers." + id, null);
            saveConfig();
            loadTiers();
            openEditor(p);
        } else if (act.equals("ed:new")) {
            openCloneMenu(p);
        } else if (act.startsWith("ed:clone:")) {
            String src = act.substring(9);
            prompt(p, "Ketik ID tier baru (2-6 huruf atau angka, contoh PRO1)", text -> createTier(p, src, text.toUpperCase()));
        } else if (act.equals("ed:kits")) {
            openKitList(p);
        } else if (act.startsWith("ed:kit:")) {
            String kn = act.substring(7);
            if (click == ClickType.SHIFT_RIGHT) {
                kitCfg.set("kits." + kn, null);
                saveKits();
                openKitList(p);
            } else {
                openKitEditor(p, kn);
            }
        } else if (act.equals("ed:kitnew")) {
            prompt(p, "Ketik nama kit baru (2-16 karakter: huruf, angka, _ atau -)", text -> {
                if (!text.matches("[A-Za-z0-9_-]{2,16}")) {
                    tell(p, "&cNama kit nggak valid.");
                    openKitList(p);
                } else {
                    openKitEditor(p, text);
                }
            });
        }
    }
}
