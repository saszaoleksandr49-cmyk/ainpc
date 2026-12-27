package ainpc;

import com.google.gson.*;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.NamespacedKey;
import org.bukkit.command.*;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

public class AiNpc extends JavaPlugin implements Listener {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final Map<UUID, List<JsonObject>> memory = new HashMap<>();
    private final Set<UUID> waiting = new HashSet<>();
    private NamespacedKey key;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        key = new NamespacedKey(this, "npc");
        getServer().getPluginManager().registerEvents(this, this);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p) || args.length != 1) return false;
        if (args[0].equals("spawn")) {
            p.getWorld().spawn(p.getLocation(), Villager.class, v -> {
                v.setAI(false);
                v.setInvulnerable(true);
                v.setSilent(true);
                v.setRemoveWhenFarAway(false);
                v.customName(Component.text(getConfig().getString("name"), NamedTextColor.GOLD));
                v.setCustomNameVisible(true);
                v.getPersistentDataContainer().set(key, PersistentDataType.BYTE, (byte) 1);
            });
            return true;
        }
        if (args[0].equals("remove")) {
            p.getNearbyEntities(5, 5, 5).stream().filter(this::isNpc).forEach(Entity::remove);
            return true;
        }
        return false;
    }

    private boolean isNpc(Entity e) {
        return e.getPersistentDataContainer().has(key, PersistentDataType.BYTE);
    }

    @EventHandler(ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        Player p = event.getPlayer();
        String text = PlainTextComponentSerializer.plainText().serialize(event.message());
        // мир можно трогать только в основном потоке
        getServer().getScheduler().runTask(this, () -> ask(p, text));
    }

    private void ask(Player p, String text) {
        if (p.getNearbyEntities(5, 5, 5).stream().noneMatch(this::isNpc)) return;
        String apiKey = getConfig().getString("api-key", "");
        if (apiKey.isBlank()) { p.sendMessage("Впиши api-key в plugins/AiNpc/config.yml и перезапусти сервер."); return; }
        UUID id = p.getUniqueId();
        if (!waiting.add(id)) return;

        List<JsonObject> history = memory.computeIfAbsent(id, k -> new ArrayList<>());
        List<JsonObject> messages = new ArrayList<>(history);
        JsonObject user = message("user", text);
        messages.add(user);

        JsonObject body = new JsonObject();
        body.addProperty("model", getConfig().getString("model"));
        body.addProperty("max_tokens", 1000);
        body.addProperty("system", getConfig().getString("character"));
        JsonArray array = new JsonArray();
        messages.forEach(array::add);
        body.add("messages", array);

        HttpRequest request = HttpRequest.newBuilder(URI.create("https://api.anthropic.com/v1/messages"))
                .timeout(Duration.ofSeconds(40))
                .header("content-type", "application/json")
                .header("x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();

        http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).whenComplete((response, error) ->
            getServer().getScheduler().runTask(this, () -> {
                waiting.remove(id);
                String answer = error == null && response.statusCode() == 200 ? read(response.body()) : "";
                if (answer.isEmpty()) {
                    getLogger().warning(error != null ? error.toString() : response.statusCode() + " " + response.body());
                    p.sendMessage(Component.text("Хранитель молчит. Причина записана в консоли сервера.", NamedTextColor.GRAY));
                    return;
                }
                history.add(user);
                history.add(message("assistant", answer));
                while (history.size() > 10) history.remove(0);
                p.sendMessage(Component.text(getConfig().getString("name") + ": ", NamedTextColor.GOLD)
                        .append(Component.text(answer, NamedTextColor.WHITE)));
            }));
    }

    private static JsonObject message(String role, String content) {
        JsonObject o = new JsonObject();
        o.addProperty("role", role);
        o.addProperty("content", content);
        return o;
    }

    private static String read(String json) {
        StringBuilder out = new StringBuilder();
        for (JsonElement e : JsonParser.parseString(json).getAsJsonObject().getAsJsonArray("content")) {
            JsonObject o = e.getAsJsonObject();
            if (o.get("type").getAsString().equals("text")) out.append(o.get("text").getAsString());
        }
        return out.toString().trim();
    }
}
