package com.example.purplepay;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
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

    private String popupText = "";
    private long popupStart = 0;

    @Override
    public void onInitializeClient() {
        load();

        KeyMapping open = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "Open PurplePay", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_RIGHT_SHIFT, KeyMapping.Category.MISC));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (open.consumeClick()) client.setScreen(new Menu());
        });

        ClientReceiveMessageEvents.ALLOW_GAME.register((message, overlay) -> {
            if (overlay) return true;
            String text = message.getString().replaceAll("§.", "").trim();
            Matcher m = PAYMENT.matcher(text);
            if (!m.matches()) return true;

            double amount = Double.parseDouble(m.group(2).replace(",", ""));
            switch (m.group(3).toUpperCase()) {
                case "K" -> amount *= 1e3;
                case "M" -> amount *= 1e6;
                case "B" -> amount *= 1e9;
                case "T" -> amount *= 1e12;
            }
            if (amount >= get("big")) show(m.group(1) + " paid you $" + m.group(2) + m.group(3));
            return amount >= get("min"); // false hides it from chat
        });

        HudRenderCallback.EVENT.register((g, delta) -> draw(g));

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> {
            var root = literal("pp");
            String[] names = {"min", "big", "size", "opacity", "seconds", "x", "y"};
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
    private static final String[] TABS = {"Payments", "Popup", "Menu"};
    // Each row: setting, label, lowest, highest
    private static final Object[][][] ROWS = {
            {{"min", "Hide payments below", 0, 0}, {"big", "Popup for payments from", 0, 0}},
            {{"size", "Popup size %", 50, 300}, {"seconds", "Seconds on screen", 1, 30},
             {"x", "Position across %", 0, 100}, {"y", "Position down %", 0, 100}},
            {{"menu", "Menu size %", 60, 160}, {"opacity", "Solidness %", 10, 100}}};

    private class Menu extends Screen {
        private static final int W = 260, H = 190;
        private int tab = 0;
        private Object[] dragging;
        private float scale = 1, left, top;
        private final long opened = System.currentTimeMillis();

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
                scale = Math.min(get("menu") / 100f, Math.min(width / (float) W, height / (float) H));
                left = (width - W * scale) / 2;
                top = (height - H * scale) / 2;
            }
            float fade = Math.min(1f, (System.currentTimeMillis() - opened) / 200f);
            int alpha = (int) (255 * fade * get("opacity") / 100f);

            g.pose().pushMatrix();
            g.pose().translate(left, top + (1 - fade) * 10);
            g.pose().scale(scale, scale);
            panel(g, 0, 0, W, H, (alpha << 24) | 0x2A0852);
            g.drawString(font, "PurplePay", 12, 10, 0xFFC9A0FF, true);

            for (int i = 0; i < TABS.length; i++) {
                int x = 10 + i * 82;
                panel(g, x, 26, 76, 18, i == tab ? 0xDD7B2FD6 : 0x663B0A75);
                g.drawCenteredString(font, TABS[i], x + 38, 31, 0xFFFFFFFF);
            }

            Object[][] rows = ROWS[tab];
            for (int i = 0; i < rows.length; i++) {
                String key = (String) rows[i][0];
                int y = 52 + i * 27;
                g.drawString(font, (String) rows[i][1], 12, y, 0xFFFFFFFF, false);
                String value = tab == 0 ? "$" + String.format("%,d", get(key)) : String.valueOf(get(key));
                g.drawString(font, value, W - 12 - font.width(value), y, 0xFFC9A0FF, false);
                int knob = 12 + (int) (fraction(rows[i]) * (W - 24));
                g.fill(12, y + 14, W - 12, y + 17, 0x66FFFFFF);
                g.fill(12, y + 14, knob, y + 17, 0xFFA855F7);
                panel(g, knob - 3, y + 11, 7, 9, 0xFFFFFFFF);
            }

            panel(g, 90, H - 26, 80, 18, 0xDD7B2FD6);
            g.drawCenteredString(font, "Test popup", W / 2, H - 21, 0xFFFFFFFF);
            g.pose().popMatrix();
        }

        private float fraction(Object[] row) {
            int value = get((String) row[0]);
            if (tab == 0) {
                int i = 0;
                while (i < MONEY.length - 1 && MONEY[i] < value) i++;
                return i / (float) (MONEY.length - 1);
            }
            int low = (int) row[2], high = (int) row[3];
            return Math.max(0, Math.min(1, (value - low) / (float) (high - low)));
        }

        private void slide(double mouseX) {
            double t = Math.max(0, Math.min(1, ((mouseX - left) / scale - 12) / (W - 24)));
            int value;
            if (tab == 0) {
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
            double x = (event.x() - left) / scale, y = (event.y() - top) / scale;
            if (y >= 26 && y < 44) {
                for (int i = 0; i < TABS.length; i++) {
                    if (x >= 10 + i * 82 && x < 86 + i * 82) tab = i;
                }
            }
            for (int i = 0; i < ROWS[tab].length; i++) {
                int rowY = 52 + i * 27;
                if (x >= 8 && x <= W - 8 && y >= rowY + 9 && y <= rowY + 22) {
                    dragging = ROWS[tab][i];
                    slide(event.x());
                }
            }
            if (x >= 90 && x < 170 && y >= H - 26 && y < H - 8) show("Steve paid you $5M");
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

    private static void panel(GuiGraphics g, int x, int y, int w, int h, int color) {
        g.fill(x + 2, y, x + w - 2, y + 1, color);
        g.fill(x + 1, y + 1, x + w - 1, y + 2, color);
        g.fill(x, y + 2, x + w, y + h - 2, color);
        g.fill(x + 1, y + h - 2, x + w - 1, y + h - 1, color);
        g.fill(x + 2, y + h - 1, x + w - 2, y + h, color);
    }

    private void show(String text) {
        popupText = text;
        popupStart = System.currentTimeMillis();
    }

    private void draw(GuiGraphics g) {
        long age = System.currentTimeMillis() - popupStart;
        long life = get("seconds") * 1000L;
        if (popupStart == 0 || age > life) return;

        // Fade and slide in, then fade out
        float fade = Math.min(1f, Math.min(age, life - age) / 300f);
        float ease = 1f - (1f - fade) * (1f - fade);
        if (ease < 0.05f) return;

        var font = Minecraft.getInstance().font;
        float scale = get("size") / 100f;
        int w = Math.max(140, font.width(popupText) + 24);
        int h = 36;
        float x = (g.guiWidth() - w * scale) * get("x") / 100f + (1f - ease) * 40f;
        float y = (g.guiHeight() - h * scale) * get("y") / 100f;

        int alpha = (int) (255 * ease * get("opacity") / 100f);
        int textAlpha = (int) (255 * ease) << 24;
        int bg = (alpha << 24) | 0x3B0A75;

        g.pose().pushMatrix();
        g.pose().translate(x, y);
        g.pose().scale(scale, scale);
        // Rounded panel
        g.fill(2, 0, w - 2, 1, bg);
        g.fill(1, 1, w - 1, 2, bg);
        g.fill(0, 2, w, h - 2, bg);
        g.fill(1, h - 2, w - 1, h - 1, bg);
        g.fill(2, h - 1, w - 2, h, bg);
        g.drawString(font, "PAYMENT", 12, 8, textAlpha | 0xC9A0FF, false);
        g.drawString(font, popupText, 12, 21, textAlpha | 0xFFFFFF, true);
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
            default -> 10;
        };
        try {
            return Integer.parseInt(settings.getProperty(key, String.valueOf(fallback)));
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
