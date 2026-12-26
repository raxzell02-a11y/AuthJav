package id.server.auth;

import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

public class PremiumCommand implements CommandExecutor {
    private final JavaCrackAuth plugin;

    public PremiumCommand(JavaCrackAuth plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Command ini hanya untuk player.");
            return true;
        }

        String name = player.getName();
        String lowerName = name.toLowerCase();
        String ip = player.getAddress() != null ? player.getAddress().getAddress().getHostAddress() : "";

        player.sendMessage(plugin.color("&e[Auth] Mengecek status akun Mojang kamu..."));

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            boolean isMojang = plugin.checkMojangPremium(name);
            if (!isMojang) {
                player.sendMessage(plugin.color("&c[Auth] Username kamu tidak terdaftar sebagai akun Java Premium di Mojang!"));
                return;
            }

            plugin.getUsersConfig().set("premium." + lowerName + ".verified", true);
            plugin.getUsersConfig().set("premium." + lowerName + ".ip", ip);
            plugin.getUsersConfig().set("crack." + lowerName, null);
            plugin.saveUsersFile();

            plugin.getPendingLogin().remove(player.getUniqueId());
            plugin.getPendingRegister().remove(player.getUniqueId());

            Bukkit.getScheduler().runTask(plugin, () -> {
                player.resetTitle();
                player.sendMessage(plugin.color("&a[Auth] Berhasil! Akun kamu sekarang terverifikasi sebagai Java Premium."));
                player.sendMessage(plugin.color("&aLain kali saat kamu masuk (dengan IP ini), kamu tidak perlu login lagi!"));
            });
        });
        return true;
    }
}
