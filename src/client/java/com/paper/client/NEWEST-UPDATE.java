package com.paper.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

public class PurplePay implements ClientModInitializer {
    // Best guess at the DonutSMP message. Change this line if payments are not detected.
    private static final Pattern PAYMENT = Pattern.compile(
            "^(\\.?\\w{1,16}) paid you \\$\\s*([\\d,]+(?:\\.\\d+)?)\\s*([KMBT]?)\\.?$",
            Pattern.CASE_INSENSITIVE);

    private final Properties settings = new Properties();
    private final Path file = FabricLoader.getInstance().getConfigDir().resolve("purplepay.properties");

    // Best guess at the message you see when you pay someone
    private static final Pattern SENT = Pattern.compile(
            "^You paid (\\.?\\w{1,16}) \\$\\s*([\\d,]+(?:\\.\\d+)?)\\s*([KMBT]?)\\.?$",
            Pattern.CASE_INSENSITIVE);

    private float shownProfit = 0;
    private long lastFrame = System.currentTimeMillis();
    private long streakChanged = 0;

    private String popupText = "";
    private boolean huge = false;
    private long popupStart = 0;

    @Override
    public void onInitializeClient() {
        load();

        KeyMapping open = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "Open PurplePay", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_RIGHT_SHIFT, KeyMapping.Category.MISC));
        KeyMapping win = key("PurplePay: add win", GLFW.GLFW_KEY_UP);
        KeyMapping loss = key("PurplePay: add loss", GLFW.GLFW_KEY_DOWN);
        KeyMapping hide = key("PurplePay: show or hide bar", GLFW.GLFW_KEY_J);
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            newDayCheck();
            tick();
            while (win.consumeClick()) {
                int streak = (int) number("streak") + 1;
                put("streak", streak);
                streakChanged = System.currentTimeMillis();
                sound(SoundEvents.EXPERIENCE_ORB_PICKUP, Math.min(2f, 0.8f + streak * 0.1f));
            }
            while (loss.consumeClick()) {
                put("streak", 0);
                streakChanged = System.currentTimeMillis();
                sound(SoundEvents.EXPERIENCE_ORB_PICKUP, 0.5f);
            }
            while (hide.consumeClick()) put("hidebar", number("hidebar") == 0 ? 1 : 0);
            while (open.consumeClick()) client.setScreen(new Menu());
        });

        ClientReceiveMessageEvents.ALLOW_GAME.register((message, overlay) -> {
            if (overlay) return true;
            readBid(message.getString());
            String text = message.getString().replaceAll("§.", "").trim();
            Matcher sent = SENT.matcher(text);
            if (sent.matches()) {
                newDayCheck();
                put("profit", number("profit") - money(sent));
                remember("Paid " + sent.group(1), -money(sent));
                return true;
            }
            Matcher m = PAYMENT.matcher(text);
            if (!m.matches()) return true;

            double amount = money(m);
            newDayCheck();
            put("profit", number("profit") + amount);
            remember("From " + m.group(1), amount);
            if (amount >= get("big")) {
                show(m.group(1) + " paid you $" + m.group(2) + m.group(3));
                if (amount >= get("huge")) crash();
                celebrate();
            }
            return amount >= get("min"); // false hides it from chat
        });

        ClientReceiveMessageEvents.ALLOW_CHAT.register((message, signed, sender, params, time) -> {
            readBid(message.getString());
            return true;
        });

        HudRenderCallback.EVENT.register((g, delta) -> {
            drawBar(g);
            drawAuction(g);
            draw(g);
        });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> {
            var root = literal("pp");
            String[] names = {"min", "big", "size", "opacity", "seconds", "popx", "popy"};
            int[] lowest = {0, 0, 50, 10, 1, 0, 0};
            int[] highest = {2_000_000_000, 2_000_000_000, 300, 100, 30, 100, 100};
            for (int i = 0; i < names.length; i++) {
                String name = names[i];
                root.then(literal(name).then(
                        argument("value", IntegerArgumentType.integer(lowest[i], highest[i])).executes(c -> {
                            settings.setProperty(name, String.valueOf(IntegerArgumentType.getInteger(c, "value")));
                            save();
                            show("Saved: " + name);
                            return 1;
                        })));
            }
            root.then(literal("reset").executes(c -> {
                put("profit", 0);
                put("streak", 0);
                show("Today has been reset");
                return 1;
            }));
            root.then(literal("bid").then(argument("name", StringArgumentType.word())
                    .then(argument("amount", StringArgumentType.word()).executes(c -> {
                        Matcher m = Pattern.compile("()([\\d.]+)([kKmMbB]?)")
                                .matcher(StringArgumentType.getString(c, "amount"));
                        if (m.matches()) bid(StringArgumentType.getString(c, "name"), money(m));
                        return 1;
                    }))));
            root.then(literal("test").executes(c -> {
                show("Steve paid you $5M");
                return 1;
            }));
            dispatcher.register(root);
        });
    }

    // ---------- Menu ----------
    private static final int[] MONEY = {0, 100, 500, 1_000, 5_000, 10_000, 50_000, 100_000,
            500_000, 1_000_000, 5_000_000, 10_000_000, 50_000_000, 100_000_000, 1_000_000_000};
    private static final String[] TABS = {"Payments", "Popups", "Style", "Home", "Auction", "Extras"};
    private static final int[] ORDER = {3, 0, 1, 4, 2, 5};
    // Each row: setting, label, lowest, highest
    private static final Object[][][] ROWS = {
            {{"min", "Hide payments below", 0, 0}, {"big", "Popup for payments from", 0, 0}, {"huge", "Huge payment from", 0, 0}},
            {{"size", "Popup size %", 50, 300}, {"seconds", "Seconds on screen", 2, 30},
             {"popx", "Position across %", 0, 100}, {"popy", "Position down %", 0, 100},
             {"anim", "Animation", 0, 3}, {"boom", "Crash effect", 0, 1}},
            {{"menu", "Menu size %", 60, 160}, {"opacity", "Solidness %", 10, 100}, {"theme", "Theme", 0, 3}},
            {},
            {{"astart", "Starting price", 0, 0}, {"astep", "Minimum raise", 0, 0}, {"alen", "Length (seconds)", 15, 300}},
            {{"barsize", "Top card size %", 60, 180}, {"swap", "Card swap seconds", 2, 15}, {"sound", "Sounds", 0, 1}}};
    private static final String[] ANIMS = {"Auto", "Classic", "Fireworks", "Solar System"};

    private static boolean isMoney(String key) {
        return key.equals("min") || key.equals("big") || key.equals("huge") || key.startsWith("ast");
    }

    private class Menu extends Screen {
        private static final int W = 260, H = 244, SIDE = 80;
        private int tab = 3;
        private Object[] dragging;
        private float scale = 1, left, top;
        private final long opened = System.currentTimeMillis();
        private float tabSlide = 0;
        private long lastDraw = System.currentTimeMillis();

        Menu() {
            super(Component.literal("PurplePay"));
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }

        @Override
        public void renderBackground(GuiGraphics g, int mx, int my, float delta) {
            // Empty so the game stays visible behind the menu
        }

        @Override
        public void render(GuiGraphics g, int mx, int my, float delta) {
            if (dragging == null) {
                scale = Math.min(get("menu") / 100f, Math.min(width / (float) (W + SIDE), height / (float) H));
                left = (width - (W + SIDE) * scale) / 2;
                top = (height - H * scale) / 2;
            }
            float fade = Math.min(1f, (System.currentTimeMillis() - opened) / 200f);
            int alpha = (int) (255 * fade * get("opacity") / 100f);

            g.pose().pushMatrix();
            g.pose().translate(left, top + (1 - fade) * 10);
            g.pose().scale(scale, scale);
            for (int i = 4; i > 0; i--) {
                panel(g, -i, -i + 2, W + i * 2, H + i * 2, (int) (16 * fade) << 24);
            }
            panel(g, 0, 0, W + SIDE, H, (alpha << 24) | 0x1E0640);
            edge(g, 0, 0, W + SIDE, H, ((int) (200 * fade) << 24) | 0xA855F7);
            g.drawString(font, "PurplePay", 12, 10, tint(0xFFC9A0FF), true);
            long now = System.currentTimeMillis();
            int slot = 0;
            for (int i = 0; i < ORDER.length; i++) if (ORDER[i] == tab) slot = i;
            tabSlide += (slot - tabSlide) * (float) (1 - Math.exp(-(now - lastDraw) / 70.0));
            lastDraw = now;
            panel(g, 6, 28 + Math.round(tabSlide * 24), 72, 20, 0xDD7B2FD6);
            for (int i = 0; i < ORDER.length; i++) {
                g.drawString(font, TABS[ORDER[i]], 14, 34 + i * 24, 0xFFFFFFFF, false);
            }
            g.fill(SIDE, 8, SIDE + 1, H - 8, 0x44C084FC);
            g.pose().translate(SIDE, 0);
            g.drawString(font, TABS[tab], 12, 14, 0xFFFFFFFF, true);

            Object[][] rows = ROWS[tab];
            for (int i = 0; i < rows.length; i++) {
                String key = (String) rows[i][0];
                int y = 52 + i * 27;
                panel(g, 7, y - 3, W - 14, 26, 0x33000000);
                g.drawString(font, (String) rows[i][1], 12, y, 0xFFFFFFFF, false);
                String value = isMoney(key) ? "$" + String.format("%,d", get(key))
                        : key.equals("theme") ? THEMES[get(key)]
                        : key.equals("anim") ? ANIMS[get(key)]
                        : key.equals("sound") || key.equals("boom") ? (get(key) == 1 ? "On" : "Off") : String.valueOf(get(key));
                g.drawString(font, value, W - 12 - font.width(value), y, tint(0xFFC9A0FF), false);
                if (key.equals("sound") || key.equals("boom")) {
                    boolean on = get(key) == 1;
                    panel(g, 12, y + 10, 30, 12, on ? 0xFFA855F7 : 0x55FFFFFF);
                    panel(g, on ? 31 : 13, y + 11, 10, 10, 0xFFFFFFFF);
                } else {
                    int knob = 14 + (int) (fraction(rows[i]) * (W - 28));
                    panel(g, 12, y + 13, W - 24, 4, 0x44FFFFFF);
                    panel(g, 12, y + 13, Math.max(4, knob - 12), 4, 0xFFA855F7);
                    panel(g, knob - 6, y + 9, 12, 12, 0x55C084FC);
                    panel(g, knob - 4, y + 11, 8, 8, 0xFFFFFFFF);
                }
            }

            if (tab == 3) {
                panel(g, 7, 49, 120, 30, 0x33000000);
                panel(g, 133, 49, 120, 30, 0x33000000);
                g.drawString(font, "Today's profit", 13, 53, tint(0xFFC9A0FF), false);
                g.drawString(font, shortMoney(number("profit")), 13, 66,
                        number("profit") < 0 ? 0xFFFF6B8A : 0xFF7CFFB0, true);
                g.drawString(font, "Win streak", 139, 53, tint(0xFFC9A0FF), false);
                g.drawString(font, String.valueOf((int) number("streak")), 139, 66, 0xFFFFD36B, true);
                panel(g, 7, 83, W - 14, 130, 0x33000000);
                g.drawString(font, "Recent payments", 13, 87, tint(0xFFC9A0FF), false);
                String history = settings.getProperty("history", "");
                String[] items = history.isEmpty() ? new String[]{"Nothing yet"} : history.split(";");
                for (int i = 0; i < items.length; i++) {
                    g.drawString(font, items[i], 13, 98 + i * 10, 0xFFFFFFFF, false);
                }
            }

            panel(g, 90, H - 26, 80, 18, 0xDD7B2FD6);
            g.drawCenteredString(font, tab != 4 ? "Test popup" : selling ? "End auction" : "Sell held item", W / 2, H - 21, 0xFFFFFFFF);
            g.pose().popMatrix();
        }

        private float fraction(Object[] row) {
            int value = get((String) row[0]);
            if (isMoney((String) row[0])) {
                int i = 0;
                while (i < MONEY.length - 1 && MONEY[i] < value) i++;
                return i / (float) (MONEY.length - 1);
            }
            int low = (int) row[2], high = (int) row[3];
            return Math.max(0, Math.min(1, (value - low) / (float) (high - low)));
        }

        private void slide(double mouseX) {
            double t = Math.max(0, Math.min(1, ((mouseX - left) / scale - SIDE - 12) / (W - 24)));
            int value;
            if (isMoney((String) dragging[0])) {
                value = MONEY[(int) Math.round(t * (MONEY.length - 1))];
            } else {
                int low = (int) dragging[2], high = (int) dragging[3];
                value = low + (int) Math.round(t * (high - low));
            }
            settings.setProperty((String) dragging[0], String.valueOf(value));
        }

        @Override
        public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
            if (event.button() != 0) return false;
            double x = (event.x() - left) / scale - SIDE, y = (event.y() - top) / scale;
            if (x < 0) {
                int i = (int) Math.floor((y - 28) / 24);
                if (i >= 0 && i < ORDER.length) {
                    tab = ORDER[i];
                    sound(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.6f);
                }
                return true;
            }
            for (int i = 0; i < ROWS[tab].length; i++) {
                int rowY = 52 + i * 27;
                if (x >= 8 && x <= W - 8 && y >= rowY + 9 && y <= rowY + 22) {
                    String name = (String) ROWS[tab][i][0];
                    if (name.equals("sound") || name.equals("boom")) {
                        put(name, get(name) == 1 ? 0 : 1);
                        sound(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.4f);
                    } else {
                        dragging = ROWS[tab][i];
                        slide(event.x());
                    }
                }
            }
            if (x >= 90 && x < 170 && y >= H - 26 && y < H - 8) {
                if (tab != 4) {
                    show("Steve paid you $50M");
                    crash();
                    celebrate();
                } else if (selling) endAuction();
                else startAuction();
            }
            return true;
        }

        @Override
        public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
            if (dragging != null) slide(event.x());
            return true;
        }

        @Override
        public boolean mouseReleased(MouseButtonEvent event) {
            if (dragging != null) save();
            dragging = null;
            return true;
        }
    }

    // Rounded shapes are drawn at double detail so the corners look smooth
    private void panel(GuiGraphics g, int x, int y, int w, int h, int color) {
        rounded(g, x, y, w, h, color, false);
    }

    private void edge(GuiGraphics g, int x, int y, int w, int h, int color) {
        rounded(g, x, y, w, h, color, true);
    }

    private void rounded(GuiGraphics g, int x, int y, int w, int h, int color, boolean outline) {
        color = tint(color);
        int W = w * 2, H = h * 2;
        int r = Math.min(14, Math.min(W, H) / 2);
        g.pose().pushMatrix();
        g.pose().translate(x, y);
        g.pose().scale(0.5f, 0.5f);
        for (int row = 0; row < H; row++) {
            int fromEnd = Math.min(row, H - 1 - row);
            int inset = 0;
            if (fromEnd < r) {
                double d = r - fromEnd - 0.5;
                inset = (int) Math.round(r - Math.sqrt(r * r - d * d));
            }
            if (!outline || fromEnd == 0) {
                g.fill(inset, row, W - inset, row + 1, color);
            } else {
                int thick = fromEnd < r / 2 ? 3 : 1;
                g.fill(inset, row, inset + thick, row + 1, color);
                g.fill(W - inset - thick, row, W - inset, row + 1, color);
            }
        }
        g.pose().popMatrix();
    }

    private static final String[] THEMES = {"Royal Purple", "Midnight", "Neon", "Minimal Dark"};

    private int tint(int color) {
        int theme = get("theme");
        if (theme == 0) return color;
        float[] hsb = java.awt.Color.RGBtoHSB((color >> 16) & 255, (color >> 8) & 255, color & 255, null);
        if (theme == 1) hsb[0] -= 0.13f;
        if (theme == 2) hsb[0] += 0.11f;
        if (theme == 3) hsb[1] *= 0.15f;
        return (color & 0xFF000000) | (java.awt.Color.HSBtoRGB(hsb[0], hsb[1], hsb[2]) & 0xFFFFFF);
    }

    private void remember(String who, double amount) {
        String old = settings.getProperty("history", "");
        String all = who + "  " + shortMoney(amount) + (old.isEmpty() ? "" : ";" + old);
        String[] items = all.split(";");
        settings.setProperty("history", String.join(";",
                java.util.Arrays.copyOf(items, Math.min(items.length, 6))));
        save();
    }

    private static KeyMapping key(String name, int code) {
        return KeyBindingHelper.registerKeyBinding(new KeyMapping(
                name, InputConstants.Type.KEYSYM, code, KeyMapping.Category.MISC));
    }

    private static double money(Matcher m) {
        double amount = Double.parseDouble(m.group(2).replace(",", ""));
        return amount * switch (m.group(3).toUpperCase()) {
            case "K" -> 1e3;
            case "M" -> 1e6;
            case "B" -> 1e9;
            case "T" -> 1e12;
            default -> 1;
        };
    }

    private double number(String key) {
        try {
            return Double.parseDouble(settings.getProperty(key, "0"));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private void put(String key, double value) {
        settings.setProperty(key, String.valueOf(value));
        save();
    }

    private void newDayCheck() {
        String today = java.time.LocalDate.now().toString();
        if (today.equals(settings.getProperty("day"))) return;
        settings.setProperty("day", today);
        settings.setProperty("streak", "0");
        put("profit", 0);
    }

    private static String shortMoney(double v) {
        String sign = v < 0 ? "-$" : "+$";
        double a = Math.abs(v);
        if (a >= 1e9) return sign + String.format("%.2fB", a / 1e9);
        if (a >= 1e6) return sign + String.format("%.2fM", a / 1e6);
        if (a >= 1e3) return sign + String.format("%.1fK", a / 1e3);
        return sign + String.format("%.0f", a);
    }

    private void sound(SoundEvent event, float pitch) {
        if (get("sound") == 0) return;
        Minecraft.getInstance().getSoundManager().play(SimpleSoundInstance.forUI(event, pitch));
    }

    private void drawBar(GuiGraphics g) {
        long now = System.currentTimeMillis();
        float dt = Math.min(0.1f, (now - lastFrame) / 1000f);
        lastFrame = now;
        double profit = number("profit");
        shownProfit += ((float) profit - shownProfit) * (float) (1 - Math.exp(-dt * 8));
        if (Math.abs(profit - shownProfit) < Math.max(1, Math.abs(profit) * 0.001)) shownProfit = (float) profit;
        if (number("hidebar") != 0) return;

        var font = Minecraft.getInstance().font;
        long period = get("swap") * 1000L;
        boolean streakTurn = (now / period) % 2 == 1;
        // A new win or loss jumps straight to the streak
        boolean changed = now - streakChanged < 2500;
        float fade = Math.min(1f, Math.min(now % period, period - now % period) / 350f);
        if (changed) {
            streakTurn = true;
            fade = Math.min(1f, (now - streakChanged) / 250f);
        }
        String title = streakTurn ? "WIN STREAK" : "TODAY";
        String value = streakTurn ? String.valueOf((int) number("streak")) : shortMoney(shownProfit);
        int color = streakTurn ? 0xFFD36B : shownProfit < 0 ? 0xFF6B8A : 0x7CFFB0;

        int w = Math.max(86, font.width(value) * 3 / 2 + 24), h = 40;
        float scale = get("barsize") / 100f;
        g.pose().pushMatrix();
        g.pose().translate((g.guiWidth() - w * scale) / 2f, 5);
        g.pose().scale(scale, scale);
        panel(g, -2, 0, w + 4, h + 3, 0x40000000);
        panel(g, 0, 0, w, h, ((int) (255 * get("opacity") / 100f) << 24) | 0x250850);
        edge(g, 0, 0, w, h, 0xDDA855F7);
        int alpha = Math.max(8, (int) (255 * fade)) << 24;
        g.drawCenteredString(font, title, w / 2, 6, tint(alpha | 0xC9A0FF));
        g.pose().translate(w / 2f, 19);
        g.pose().scale(1.5f, 1.5f);
        g.drawCenteredString(font, value, 0, 0, alpha | color);
        g.pose().popMatrix();
    }

    private static final Pattern BID = Pattern.compile(
            "^(?:[^:]{0,24}? )?(\\.?\\w{1,16})\\s*[:\u00bb>]+\\s*!bid\\s+\\$?([\\d,]+(?:\\.\\d+)?)\\s*([KMBT]?)$",
            Pattern.CASE_INSENSITIVE);
    private ItemStack item = ItemStack.EMPTY;
    private boolean selling = false;
    private long ends = 0;
    private double best = 0;
    private String bidder = "";
    private int bids = 0;
    private final java.util.List<Object[]> queue = new java.util.ArrayList<>();

    private void readBid(String text) {
        Matcher m = BID.matcher(text.replaceAll("\u00a7.", "").trim());
        if (m.matches()) bid(m.group(1), money(m));
    }

    private void bid(String name, double amount) {
        double needed = bids == 0 ? get("astart") : best + get("astep");
        if (!selling || amount < needed) return;
        best = amount;
        bidder = name;
        bids++;
        ends = Math.max(ends, System.currentTimeMillis() + 10_000); // anti-snipe
        later(0, SoundEvents.EXPERIENCE_ORB_PICKUP, 1.2f);
        later(90, SoundEvents.AMETHYST_BLOCK_CHIME, 1.6f);
    }

    private void startAuction() {
        var player = Minecraft.getInstance().player;
        if (player == null || player.getMainHandItem().isEmpty()) {
            show("Hold an item first");
            return;
        }
        item = player.getMainHandItem().copy();
        selling = true;
        best = 0;
        bids = 0;
        bidder = "";
        ends = System.currentTimeMillis() + get("alen") * 1000L;
        later(0, SoundEvents.BEACON_ACTIVATE, 1.2f);
    }

    private void endAuction() {
        selling = false;
        show(bids == 0 ? "Auction ended: no bids" : bidder + " wins at " + shortMoney(best).substring(1));
        if (bids > 0) {
            huge = true;
            celebrate();
        }
    }

    private void later(int delay, SoundEvent event, float pitch) {
        queue.add(new Object[]{System.currentTimeMillis() + delay, event, pitch});
    }

    private void tick() {
        long now = System.currentTimeMillis();
        queue.removeIf(q -> {
            if ((long) q[0] > now) return false;
            sound((SoundEvent) q[1], (float) q[2]);
            return true;
        });
        if (selling && now >= ends) endAuction();
    }

    private int style() {
        int anim = get("anim");
        return anim != 0 ? anim : huge ? 3 : 2;
    }

    private void celebrate() {
        if (style() == 2) {
            for (int i = 0; i < 3; i++) {
                later(i * 350, SoundEvents.FIREWORK_ROCKET_LAUNCH, 1f + i * 0.1f);
                later(i * 350 + 300, SoundEvents.FIREWORK_ROCKET_BLAST, 0.9f + i * 0.15f);
            }
            later(1300, SoundEvents.FIREWORK_ROCKET_TWINKLE, 1f);
        } else if (style() == 3) {
            later(0, SoundEvents.BEACON_ACTIVATE, 0.8f);
            for (int i = 0; i < 6; i++) later(250 + i * 140, SoundEvents.AMETHYST_BLOCK_CHIME, 0.7f + i * 0.2f);
            later(1200, SoundEvents.UI_TOAST_CHALLENGE_COMPLETE, 1f);
        }
        if (huge && get("boom") == 1) later(0, SoundEvents.GENERIC_EXPLODE.value(), 0.9f);
    }

    private void dot(GuiGraphics g, double x, double y, int size, int color) {
        panel(g, (int) x - size / 2, (int) y - size / 2, size, size, color);
    }

    private void effects(GuiGraphics g, long age, int w, int h, float fade) {
        int a = (int) (255 * fade) << 24;
        if (style() == 3) {
            double t = age / 1000.0;
            int[] colors = {0xFFB86B, 0x7CC8FF, 0xFF7AC8, 0x7CFFB0, 0xD8B4FE};
            for (int i = 0; i < 5; i++) {
                double rx = w / 2.0 + 14 + i * 14, ry = h / 2.0 + 8 + i * 9;
                for (int d = 0; d < 48; d++) {
                    double o = d * Math.PI / 24;
                    int px = (int) (w / 2.0 + Math.cos(o) * rx), py = (int) (h / 2.0 + Math.sin(o) * ry);
                    g.fill(px, py, px + 1, py + 1, ((int) (110 * fade) << 24) | 0xFFFFFF);
                }
                double o = t * (1.8 - i * 0.25) + i * 1.7;
                dot(g, w / 2.0 + Math.cos(o) * rx, h / 2.0 + Math.sin(o) * ry, 5 + i % 3 * 2, a | colors[i]);
            }
        } else if (style() == 2) {
            for (int burst = 0; burst < 6; burst++) {
                float t = (age - burst * 250 - 200) / 900f;
                if (t <= 0 || t >= 1) continue;
                int bx = burst % 2 == 0 ? -40 : w + 40, by = h / 2 + (burst % 3 - 1) * 30;
                int color = new int[]{0xFFD36B, 0xC084FC, 0x7CFFB0}[burst % 3];
                for (int i = 0; i < 18; i++) {
                    double o = i * Math.PI / 9, far = 34 * Math.sqrt(t);
                    dot(g, bx + Math.cos(o) * far, by + Math.sin(o) * far + 14 * t * t, 3,
                            ((int) (255 * (1 - t) * fade) << 24) | color);
                }
            }
        }
    }

    private void drawAuction(GuiGraphics g) {
        if (item.isEmpty() || (!selling && System.currentTimeMillis() - ends > 8000)) return;
        var font = Minecraft.getInstance().font;
        long now = System.currentTimeMillis();
        g.pose().pushMatrix();
        g.pose().translate(6, g.guiHeight() / 2f - 80);
        panel(g, 0, 0, 120, 160, 0xD01E0640);
        edge(g, 0, 0, 120, 160, 0xFFA855F7);
        g.drawCenteredString(font, selling ? "LIVE AUCTION" : "ENDED", 60, 6, tint(0xFFC9A0FF));
        panel(g, 32, 60, 56, 7, 0x88A855F7); // platform
        g.pose().pushMatrix();
        g.pose().translate(60, 40 + (float) Math.sin(now / 350.0) * 4);
        float turn = (float) Math.cos(now / 700.0);
        g.pose().scale(2.4f * Math.max(0.12f, Math.abs(turn)), 2.4f);
        g.renderItem(item, -8, -8);
        g.pose().popMatrix();
        g.drawCenteredString(font, item.getHoverName(), 60, 72, 0xFFFFFFFF);
        int y = 84, shown = 0;
        for (var e : item.getEnchantments().entrySet()) {
            if (shown++ == 3) break;
            g.drawCenteredString(font, Enchantment.getFullname(e.getKey(), e.getIntValue()), 60, y, 0xFFB9A7D9);
            y += 9;
        }
        String top = bids == 0 ? "Start " + shortMoney(get("astart")).substring(1) : shortMoney(best).substring(1);
        g.drawCenteredString(font, top, 60, 116, 0xFF7CFFB0);
        g.drawCenteredString(font, bids == 0 ? "No bids yet" : bidder, 60, 128, 0xFFFFD36B);
        long left = Math.max(0, (ends - now + 999) / 1000);
        g.drawCenteredString(font, (selling ? left + "s  |  " : "") + bids + " bids", 60, 144, 0xFFFFFFFF);
        g.pose().popMatrix();
    }

    private void crash() {
        huge = true;
    }

    private void draw(GuiGraphics g) {
        long age = System.currentTimeMillis() - popupStart;
        long life = get("seconds") * 1000L;
        if (popupStart == 0 || age > life) return;

        float in = Math.min(1f, age / 250f);
        float ease = 1f - (1f - in) * (1f - in) * (1f - in);
        float fade = Math.min(ease, Math.min(1f, (life - age) / 350f));
        if (fade < 0.05f) return;
        boolean crash = huge && get("boom") == 1;

        var font = Minecraft.getInstance().font;
        int w = Math.max(160, font.width(popupText) * 3 / 2 + 32), h = 46;
        float scale = get("size") / 100f * (crash ? 1.25f + (1f - ease) : 0.8f + 0.2f * ease);
        float shake = crash ? Math.max(0, 1f - age / 700f) * 7f : 0;
        float cx = g.guiWidth() * get("popx") / 100f + (float) Math.sin(age / 18.0) * shake;
        float cy = g.guiHeight() * get("popy") / 100f + (float) Math.cos(age / 23.0) * shake;

        g.pose().pushMatrix();
        g.pose().translate(cx, cy);
        g.pose().scale(scale, scale);
        g.pose().translate(-w / 2f, -h / 2f);

        // Shockwave rings and flying sparks
        if (crash && age < 1100) {
            for (int ring = 0; ring < 3; ring++) {
                float t = (age - ring * 140) / 800f;
                if (t <= 0 || t >= 1) continue;
                int grow = (int) (50 * t);
                edge(g, -grow, -grow, w + grow * 2, h + grow * 2, ((int) (220 * (1 - t)) << 24) | 0xD8B4FE);
            }
            float t = age / 1100f;
            for (int i = 0; i < 36; i++) {
                double angle = i * 2.4;
                double far = (40 + (i % 5) * 16) * Math.sqrt(t);
                int sx = w / 2 + (int) (Math.cos(angle) * (w / 3.0 + far));
                int sy = h / 2 + (int) (Math.sin(angle) * (h / 2.0 + far));
                int spark = i % 3 == 0 ? 0xFFD36B : 0xC084FC;
                g.fill(sx, sy, sx + 3, sy + 3, tint(((int) (255 * (1 - t)) << 24) | spark));
            }
        }

        effects(g, age, w, h, fade);
        int alpha = Math.max(8, (int) (255 * fade)) << 24;
        panel(g, -3, 1, w + 6, h + 4, (int) (70 * fade) << 24);
        panel(g, 0, 0, w, h, ((int) (235 * fade) << 24) | 0x2A0860);
        edge(g, 0, 0, w, h, alpha | (crash ? 0xFFD36B : 0xA855F7));
        g.drawCenteredString(font, crash ? "HUGE PAYMENT!" : "PAYMENT", w / 2, 7,
                tint(alpha | (crash ? 0xFFD36B : 0xC9A0FF)));
        g.fill(6, h - 5, 6 + (int) ((w - 12) * (1f - age / (float) life)), h - 4, tint(alpha | 0xC084FC));
        g.pose().translate(w / 2f, 22);
        g.pose().scale(1.5f, 1.5f);
        g.drawCenteredString(font, popupText, 0, 0, alpha | 0xFFFFFF);
        g.pose().popMatrix();
    }

    private int get(String key) {
        int fallback = switch (key) {
            case "min" -> 1000;
            case "big" -> 1_000_000;
            case "size" -> 100;
            case "opacity" -> 70;
            case "seconds" -> 5;
            case "x" -> 98;
            case "menu" -> 100;
            case "sound" -> 1;
            case "theme" -> 0;
            case "huge" -> 10_000_000;
            case "popx" -> 50;
            case "popy" -> 30;
            case "barsize" -> 100;
            case "swap" -> 5;
            case "boom" -> 1;
            case "anim" -> 0;
            case "astart" -> 1_000_000;
            case "astep" -> 100_000;
            case "alen" -> 60;
            default -> 10;
        };
        try {
            return (int) Double.parseDouble(settings.getProperty(key, String.valueOf(fallback)));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private void load() {
        if (!Files.exists(file)) return;
        try (var in = Files.newInputStream(file)) {
            settings.load(in);
        } catch (Exception e) {
            System.err.println("PurplePay could not load settings: " + e);
        }
    }

    private void save() {
        try (var out = Files.newOutputStream(file)) {
            settings.store(out, "PurplePay");
        } catch (Exception e) {
            System.err.println("PurplePay could not save settings: " + e);
        }
    }
}
