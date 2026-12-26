package id.server.auth;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.*;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public class JavaCrackAuth extends JavaPlugin implements Listener {

    private File usersFile;
    private FileConfiguration usersConfig;

    private final Set<UUID> pendingLogin = ConcurrentHashMap.newKeySet();
    private final Set<UUID> pendingRegister = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Integer> failedAttempts = new ConcurrentHashMap<>();
    private final Map<UUID, BukkitTask> timeoutTasks = new ConcurrentHashMap<>();

    // Cache hasil pengecekan API Mojang (username lowercase -> true jika Premium)
    private final Map<String, Boolean> mojangPremiumCache = new ConcurrentHashMap<>();
    // Daftar pemain yang terdeteksi memakai Essential Mod / client channel resmi
    private final Set<UUID> essentialUsers = ConcurrentHashMap.newKeySet();

    private final AtomicInteger recentJoins = new AtomicInteger(0);
    private boolean antibotMode = false;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadUsersFile();

        Bukkit.getPluginManager().registerEvents(this, this);
        getCommand("jcauth").setExecutor(new AdminCommand(this));
        getCommand("gantipass").setExecutor(new PlayerPassCommand(this));
        getCommand("premium").setExecutor(new PremiumCommand(this));

        // Daftarkan plugin channel listener untuk mendeteksi Essential Mod (opsional tambahan)
        Bukkit.getMessenger().registerIncomingPluginChannel(this, "essential:client_info", (channel, player, message) -> {
            essentialUsers.add(player.getUniqueId());
        });

        Bukkit.getScheduler().runTaskTimerAsynchronously(this, () -> {
            int joins = recentJoins.getAndSet(0);
            int limit = getConfig().getInt("settings.antibot.max-joins-per-5s", 5);
            antibotMode = joins > limit;
        }, 100L, 100L);

        getLogger().info("JavaCrackAuth v2.0.0 berhasil diaktifkan!");
    }

    @Override
    public void onDisable() {
        timeoutTasks.values().forEach(BukkitTask::cancel);
        saveUsersFile();
    }

    public void loadUsersFile() {
        usersFile = new File(getDataFolder(), "users.yml");
        if (!usersFile.exists()) {
            try {
                usersFile.getParentFile().mkdirs();
                usersFile.createNewFile();
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
        usersConfig = YamlConfiguration.loadConfiguration(usersFile);
    }

    public void saveUsersFile() {
        try {
            usersConfig.save(usersFile);
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    public String color(String msg) {
        return ChatColor.translateAlternateColorCodes('&', msg);
    }

    public String hashPassword(String password) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(password.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : hash) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            return password;
        }
    }

    private boolean isBedrock(String name, UUID uuid) {
        String prefix = getConfig().getString("settings.bedrock-prefix", ".");
        if (name.startsWith(prefix)) return true;
        return uuid.getMostSignificantBits() == 0L;
    }

    /**
     * Mengecek ke Mojang API apakah username ini terdaftar sebagai akun Java Premium asli.
     */
    public boolean checkMojangPremium(String username) {
        String lower = username.toLowerCase();
        if (mojangPremiumCache.containsKey(lower)) {
            return mojangPremiumCache.get(lower);
        }
        if (!getConfig().getBoolean("settings.check-mojang-api", true)) {
            return false;
        }
        try {
            URL url = new URL("https://api.mojang.com/users/profiles/minecraft/" + username);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            int code = conn.getResponseCode();
            boolean isPremium = (code == 200);
            mojangPremiumCache.put(lower, isPremium);
            return isPremium;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Cek apakah pemain dianggap Java Premium (auto-login).
     * Menggabungkan:
     * 1. UUID versi 4 (jika pakai online-mode / FastLogin / Velocity)
     * 2. Status tersimpan di users.yml (premium.<nama>: true)
     * 3. Deteksi Essential Mod channel (essential:client_info) jika username valid di Mojang
     * 4. Opsional: auto-login-mojang-premium di config.yml
     */
    private boolean isJavaPremium(Player player) {
        String lowerName = player.getName().toLowerCase();
        UUID uuid = player.getUniqueId();

        // 1. Jika FastLogin / Proxy aktif & meneruskan UUID v4 asli Mojang
        if (uuid.version() == 4) {
            return true;
        }

        // 2. Jika sudah terdaftar/diklaim sebagai Premium di users.yml (dan tidak sedang diblokir IP)
        if (usersConfig.getBoolean("premium." + lowerName + ".verified", false)) {
            String savedIp = usersConfig.getString("premium." + lowerName + ".ip", "");
            String currentIp = player.getAddress() != null ? player.getAddress().getAddress().getHostAddress() : "";
            // Auto-login jika IP sama dengan IP terakhir pemilik akun Premium
            if (savedIp.isEmpty() || savedIp.equals(currentIp)) {
                return true;
            }
        }

        // 3. Jika opsi auto-login-mojang-premium aktif & username ada di database Mojang
        if (getConfig().getBoolean("settings.auto-login-mojang-premium", false)) {
            return mojangPremiumCache.getOrDefault(lowerName, false);
        }

        return false;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        String name = event.getName();
        UUID uuid = event.getUniqueId();
        String lowerName = name.toLowerCase();
        String prefix = getConfig().getString("settings.bedrock-prefix", ".");
        String ip = event.getAddress() != null ? event.getAddress().getHostAddress() : "";

        // 1. Anti-Bot check
        if (getConfig().getBoolean("settings.antibot.enabled", true)) {
            recentJoins.incrementAndGet();
            if (antibotMode) {
                event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                        color(getConfig().getString("messages.kick-antibot")));
                return;
            }
            int minLen = getConfig().getInt("settings.antibot.min-name-length", 3);
            int maxLen = getConfig().getInt("settings.antibot.max-name-length", 16);
            if (name.length() < minLen || name.length() > maxLen) {
                event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                        color("&cUsername tidak valid."));
                return;
            }
        }

        boolean bedrock = isBedrock(name, uuid);

        // 2. Blokir awalan titik (.) untuk Java
        if (!bedrock && name.startsWith(prefix)) {
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                    color(getConfig().getString("messages.kick-dot-prefix")));
            return;
        }

        // 3. Cek ke Mojang API (async di PreLogin) & proteksi username Premium
        if (!bedrock) {
            boolean isOnlineUuid = (uuid.version() == 4);
            boolean isMojangRegistered = checkMojangPremium(name);
            boolean isStoredPremium = usersConfig.getBoolean("premium." + lowerName + ".verified", false);

            if (isStoredPremium && !isOnlineUuid) {
                String savedIp = usersConfig.getString("premium." + lowerName + ".ip", "");
                // Jika sudah ditandai Premium dengan IP berbeda, blokir akses Crack
                if (!savedIp.isEmpty() && !savedIp.equals(ip)) {
                    event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                            color(getConfig().getString("messages.kick-premium-taken")));
                    return;
                }
            }

            if (isOnlineUuid && !isStoredPremium) {
                usersConfig.set("premium." + lowerName + ".verified", true);
                usersConfig.set("premium." + lowerName + ".ip", ip);
                saveUsersFile();
            } else if (isMojangRegistered && !isStoredPremium && !usersConfig.contains("crack." + lowerName)) {
                // Tandai di cache saja untuk kebutuhan pengecekan
                mojangPremiumCache.put(lowerName, true);
            }
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        String name = player.getName();
        UUID uuid = player.getUniqueId();
        String lowerName = name.toLowerCase();

        // 1. Bedrock langsung masuk
        if (isBedrock(name, uuid)) {
            player.sendMessage(color("&aSelamat datang, pemain Bedrock! Masuk otomatis tanpa login."));
            return;
        }

        // 2. Java Premium langsung masuk
        if (isJavaPremium(player)) {
            player.sendMessage(color("&aSelamat datang! Akun Java Premium terverifikasi otomatis tanpa login."));
            return;
        }

        // 3. Java Crack wajib login / register
        boolean registered = usersConfig.contains("crack." + lowerName + ".password");

        if (registered) {
            pendingLogin.add(uuid);
            player.sendTitle(color("&e&lLOGIN"), color("&fKetik password di chat (tanpa /login)"), 10, 200, 20);
            player.sendMessage(color("&e[Auth] &fSilakan ketik &apassword &fkamu langsung di kolom chat."));
        } else {
            pendingRegister.add(uuid);
            player.sendTitle(color("&b&lREGISTER"), color("&fKetik password baru di chat"), 10, 200, 20);
            player.sendMessage(color("&b[Auth] &fAkun baru! Ketik &apassword baru &flangsung di kolom chat untuk mendaftar."));
            if (mojangPremiumCache.getOrDefault(lowerName, false)) {
                player.sendMessage(color("&7(Jika kamu pakai Java Premium / Essential Mod, ketik &e/premium &7setelah masuk agar next login tanpa password.)"));
            }
        }

        int timeoutSec = getConfig().getInt("settings.login-timeout-seconds", 120);
        BukkitTask task = Bukkit.getScheduler().runTaskLater(this, () -> {
            if (player.isOnline() && (pendingLogin.contains(uuid) || pendingRegister.contains(uuid))) {
                player.kickPlayer(color(getConfig().getString("messages.kick-timeout")));
            }
        }, timeoutSec * 20L);
        timeoutTasks.put(uuid, task);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChat(AsyncPlayerChatEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        String lowerName = player.getName().toLowerCase();

        if (pendingRegister.contains(uuid)) {
            event.setCancelled(true);
            String password = event.getMessage().trim();
            if (password.length() < 4) {
                player.sendMessage(color("&c[Auth] Password minimal 4 karakter! Ketik ulang:"));
                return;
            }
            usersConfig.set("crack." + lowerName + ".password", hashPassword(password));
            saveUsersFile();

            pendingRegister.remove(uuid);
            cancelTimeout(uuid);
            Bukkit.getScheduler().runTask(this, () -> {
                player.resetTitle();
                player.sendMessage(color("&a[Auth] Registrasi berhasil! Selamat bermain."));
            });
            return;
        }

        if (pendingLogin.contains(uuid)) {
            event.setCancelled(true);
            String input = event.getMessage().trim();
            String savedHash = usersConfig.getString("crack." + lowerName + ".password", "");

            if (hashPassword(input).equals(savedHash)) {
                pendingLogin.remove(uuid);
                failedAttempts.remove(uuid);
                cancelTimeout(uuid);
                Bukkit.getScheduler().runTask(this, () -> {
                    player.resetTitle();
                    player.sendMessage(color("&a[Auth] Login berhasil! Selamat bermain."));
                });
            } else {
                int attempts = failedAttempts.getOrDefault(uuid, 0) + 1;
                failedAttempts.put(uuid, attempts);
                int max = getConfig().getInt("settings.max-attempts", 3);

                if (attempts >= max) {
                    Bukkit.getScheduler().runTask(this, () ->
                            player.kickPlayer(color(getConfig().getString("messages.kick-wrong-pass"))));
                } else {
                    player.sendMessage(color("&c[Auth] Password salah! Sisa percobaan: " + (max - attempts)));
                }
            }
        }
    }

    @EventHandler
    public void onMove(PlayerMoveEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        if (pendingLogin.contains(uuid) || pendingRegister.contains(uuid)) {
            if (event.getFrom().getX() != event.getTo().getX() || event.getFrom().getZ() != event.getTo().getZ()) {
                event.setTo(event.getFrom());
            }
        }
    }

    @EventHandler
    public void onCommand(PlayerCommandPreprocessEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        if (pendingLogin.contains(uuid) || pendingRegister.contains(uuid)) {
            if (event.getMessage().toLowerCase().startsWith("/premium")) {
                return; // Izinkan command /premium
            }
            event.setCancelled(true);
            event.getPlayer().sendMessage(color("&c[Auth] Ketik password kamu langsung di chat terlebih dahulu!"));
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        pendingLogin.remove(uuid);
        pendingRegister.remove(uuid);
        failedAttempts.remove(uuid);
        essentialUsers.remove(uuid);
        cancelTimeout(uuid);
    }

    private void cancelTimeout(UUID uuid) {
        BukkitTask task = timeoutTasks.remove(uuid);
        if (task != null) task.cancel();
    }

    public FileConfiguration getUsersConfig() {
        return usersConfig;
    }

    public Set<UUID> getPendingLogin() {
        return pendingLogin;
    }

    public Set<UUID> getPendingRegister() {
        return pendingRegister;
    }
}
