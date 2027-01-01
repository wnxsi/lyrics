package himmellyrics;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.ConcurrentHashMap;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.resources.Identifier;

public class HimmelLyrics implements ClientModInitializer {
    static class Config {
        String farbe = "#55FFFF";
        String schrift = "minecraft:default"; // oder minecraft:uniform, minecraft:alt
        String animation = "welle"; // welle, regenbogen, tippen, puls, keine
        float groesse = 3f;
        float hoehe = 25f; // Grad ueber dem Horizont
        String ecke = "oben_links"; // oben_rechts, unten_links, unten_rechts, aus
        long versatzMs = 0;
    }
    record Song(String title, String artist, long pos, long dur, boolean playing, long read) {
        long now() { return playing ? pos + System.currentTimeMillis() - read : pos; }
    }

    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private final Path dir = FabricLoader.getInstance().getConfigDir().resolve("himmellyrics");
    private Config cfg = new Config();
    private volatile Song song;
    private final Map<String, String> online = new ConcurrentHashMap<>();
    private final HttpClient http = HttpClient.newHttpClient();
    private TreeMap<Long, String> lines = new TreeMap<>();
    private String shown = "";
    private long lastReload, lineStart;

    @Override
    public void onInitializeClient() {
        try {
            Files.createDirectories(dir.resolve("lyrics"));
            if (!Files.exists(dir.resolve("config.json")))
                Files.writeString(dir.resolve("config.json"), gson.toJson(cfg));
            startSpotify();
        } catch (IOException e) {
            e.printStackTrace();
        }
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("himmellyrics", "hud"), this::draw);
    }

    private void startSpotify() throws IOException {
        Path script = dir.resolve("spotify.ps1");
        try (InputStream in = getClass().getResourceAsStream("/spotify.ps1")) {
            Files.copy(in, script, StandardCopyOption.REPLACE_EXISTING);
        }
        Process p = new ProcessBuilder("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass",
                "-File", script.toString()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        Runtime.getRuntime().addShutdownHook(new Thread(p::destroy));
        Thread t = new Thread(() -> {
            try (var r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                for (String l; (l = r.readLine()) != null; ) {
                    String[] a = l.split("\t");
                    song = a.length < 5 ? null : new Song(a[0], a[1], Long.parseLong(a[2]),
                            Long.parseLong(a[3]), Boolean.parseBoolean(a[4]), System.currentTimeMillis());
                }
            } catch (Exception e) {
                e.printStackTrace();
            }
        });
        t.setDaemon(true);
        t.start();
    }

    // Laedt Einstellungen und Lyrics jede Sekunde neu
    private void reload(Song s) {
        if (System.currentTimeMillis() - lastReload < 1000) return;
        lastReload = System.currentTimeMillis();
        try {
            Config c = gson.fromJson(Files.readString(dir.resolve("config.json")), Config.class);
            if (c != null) cfg = c;
        } catch (Exception ignored) { }
        var next = new TreeMap<Long, String>();
        Path file = dir.resolve("lyrics").resolve(s.title().replaceAll("[\\\\/:*?\"<>|]", "_") + ".lrc");
        try {
            Pattern p = Pattern.compile("\\[(\\d+):(\\d+(?:\\.\\d+)?)\\](.*)");
            String raw = Files.exists(file) ? Files.readString(file) : search(s);
            for (String l : raw.lines().toList()) {
                Matcher m = p.matcher(l.strip());
                if (m.matches())
                    next.put(Long.parseLong(m.group(1)) * 60000 + (long) (Double.parseDouble(m.group(2)) * 1000),
                            m.group(3).strip());
            }
        } catch (IOException ignored) { }
        lines = next;
    }

    // Sucht zeitgestempelte Lyrics bei LRCLIB, einmal pro Song
    private String search(Song s) {
        String key = s.artist() + "\n" + s.title();
        String found = online.putIfAbsent(key, "");
        if (found != null) return found;
        var request = HttpRequest.newBuilder(URI.create("https://lrclib.net/api/search?track_name="
                        + URLEncoder.encode(s.title(), StandardCharsets.UTF_8)
                        + "&artist_name=" + URLEncoder.encode(s.artist(), StandardCharsets.UTF_8)))
                .header("User-Agent", "HimmelLyrics/0.2").build();
        http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).thenAccept(res -> {
            for (var el : JsonParser.parseString(res.body()).getAsJsonArray()) {
                var o = el.getAsJsonObject();
                var synced = o.get("syncedLyrics");
                if (synced == null || synced.isJsonNull()) continue;
                // Laenge muss ungefaehr passen, sonst stimmt das Timing nicht
                if (s.dur() > 0 && Math.abs(o.get("duration").getAsDouble() - s.dur() / 1000.0) > 5) continue;
                online.put(key, synced.getAsString());
                break;
            }
        });
        return "";
    }

    private static Component styled(String text, String font) {
        Identifier id = Identifier.tryParse(font);
        var c = Component.literal(text);
        return id == null ? c : c.withStyle(st -> st.withFont(new FontDescription.Resource(id)));
    }

    private void draw(GuiGraphicsExtractor g) {
        Minecraft mc = Minecraft.getInstance();
        Song s = song;
        if (s == null || mc.player == null) return;
        reload(s);
        corner(g, mc, s);

        var entry = lines.floorEntry(s.now() + cfg.versatzMs);
        if (entry == null) return;
        String text = entry.getValue();
        if (!text.equals(shown)) { shown = text; lineStart = System.currentTimeMillis(); }

        // Position am Himmel aus der Blickrichtung berechnen
        double angle = -cfg.hoehe - mc.player.getXRot();
        if (Math.abs(angle) > 70) return;
        double fov = mc.options.fov().get();
        float y = (float) (g.guiHeight() / 2.0
                * (1 + Math.tan(Math.toRadians(angle)) / Math.tan(Math.toRadians(fov / 2))));

        String anim = cfg.animation;
        double time = System.currentTimeMillis() / 1000.0;
        if (anim.equals("tippen"))
            text = text.substring(0, (int) Math.min(text.length(), (System.currentTimeMillis() - lineStart) / 50));
        int total = mc.font.width(styled(text, cfg.schrift));
        if (total == 0) return;
        float scale = Math.min(cfg.groesse, g.guiWidth() * 0.9f / total);
        if (anim.equals("puls")) scale *= 1 + 0.08f * (float) Math.sin(time * 5);
        int color = color();

        g.pose().pushMatrix();
        g.pose().translate(g.guiWidth() / 2f, y);
        g.pose().scale(scale, scale);
        int x = -total / 2;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            Component ch = styled(Character.toString(cp), cfg.schrift);
            int dy = anim.equals("welle") ? (int) Math.round(Math.sin(time * 4 + i * 0.5) * 3) : 0;
            int col = anim.equals("regenbogen")
                    ? 0xFF000000 | java.awt.Color.HSBtoRGB((float) (time * 0.3 + i * 0.04), 0.8f, 1f) : color;
            g.text(mc.font, ch, x, dy, col, true);
            x += mc.font.width(ch);
            i += Character.charCount(cp);
        }
        g.pose().popMatrix();
    }

    private int color() {
        try {
            return 0xFF000000 | Integer.parseInt(cfg.farbe.replace("#", ""), 16);
        } catch (NumberFormatException e) {
            return 0xFFFFFFFF;
        }
    }

    private void corner(GuiGraphicsExtractor g, Minecraft mc, Song s) {
        if (cfg.ecke.equals("aus")) return;
        long sec = s.now() / 1000, dur = s.dur() / 1000;
        String a = s.title() + " - " + s.artist();
        String b = String.format("%d:%02d / %d:%02d", sec / 60, sec % 60, dur / 60, dur % 60);
        int w = Math.max(mc.font.width(a), mc.font.width(b)) + 8;
        int x = cfg.ecke.endsWith("rechts") ? g.guiWidth() - w - 4 : 4;
        int y = cfg.ecke.startsWith("unten") ? g.guiHeight() - 28 : 4;
        g.fill(x, y, x + w, y + 24, 0x90000000);
        g.text(mc.font, a, x + 4, y + 3, color(), true);
        g.text(mc.font, b, x + 4, y + 13, 0xFFFFFFFF, true);
    }
}
